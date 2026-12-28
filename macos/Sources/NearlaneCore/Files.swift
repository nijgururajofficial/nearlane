import CryptoKit
import Foundation
import UniformTypeIdentifiers

public struct FileTransfer: Identifiable, Equatable, Sendable {
    public enum Problem: String, Sendable {
        case disconnected, noSpace = "no_space", checksum = "checksum_mismatch", saveFailed = "save_failed"
        case unreadable, gone, folder
    }
    public enum State: Equatable, Sendable { case waiting, active, done, cancelled, failed(Problem) }

    public let id: UUID
    public let device: Fingerprint
    public let incoming: Bool
    /// A photo this Mac asked for, not something the phone sent by itself.
    public internal(set) var requested = false
    public internal(set) var name: String
    public internal(set) var size: Int64
    public internal(set) var state = State.waiting
    public internal(set) var bytes: Int64 = 0
    public internal(set) var bytesPerSecond: Double = 0
    /// The file being sent, or where a received one was saved.
    public internal(set) var url: URL?
    public let started = Date()

    public var fraction: Double { state == .done ? 1 : size > 0 ? Double(bytes) / Double(size) : 0 }
    public var isRunning: Bool { state == .waiting || state == .active }
    public var canRetry: Bool { !isRunning && state != .done }
}

/// Body of a binary frame: 16 bytes of transfer ID, 8 bytes of offset, data.
struct FileChunk {
    static let maxData = 256 * 1024
    let id: UUID, offset: Int64, data: Data

    init(id: UUID, offset: Int64, data: Data) { self.id = id; self.offset = offset; self.data = data }

    init?(_ body: Data) {
        guard body.count > 24, body.count <= 24 + Self.maxData else { return nil }
        let bytes = [UInt8](body.prefix(24))
        id = bytes.withUnsafeBytes { UUID(uuid: $0.loadUnaligned(as: uuid_t.self)) }
        let raw = bytes[16...].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        guard let offset = Int64(exactly: raw) else { return nil }
        self.offset = offset
        data = body.dropFirst(24)
    }

    var body: Data {
        var out = Data(capacity: 24 + data.count)
        withUnsafeBytes(of: id.uuid) { out.append(contentsOf: $0) }
        withUnsafeBytes(of: UInt64(offset).bigEndian) { out.append(contentsOf: $0) }
        out.append(data)
        return out
    }
}

public enum FileNames {
    /// A plain file name from whatever another device suggested.
    public static func safe(_ raw: String) -> String {
        let last = raw.split(whereSeparator: { "/\\".contains($0) }).last.map(String.init) ?? ""
        let kept = last.unicodeScalars.filter {
            $0.properties.generalCategory != .control && !$0.properties.isBidiControl && $0 != ":"
        }
        // A leading dot would hide the file.
        var name = String(String.UnicodeScalarView(kept)).trimmingCharacters(in: .whitespaces)
        while name.hasPrefix(".") { name.removeFirst() }
        if name.isEmpty { return "File" }
        let ext = (name as NSString).pathExtension
        guard name.utf8.count > 200 else { return name }
        var stem = (name as NSString).deletingPathExtension
        let keepExt = !ext.isEmpty && ext.utf8.count <= 20
        while stem.utf8.count > 175 { stem.removeLast() }
        return keepExt ? "\(stem).\(ext)" : stem
    }

    /// Creates an empty file that did not exist before: `name.pdf`, then `name 2.pdf` and so on.
    public static func claim(_ name: String, in folder: URL) throws -> URL {
        let ext = (name as NSString).pathExtension, stem = (name as NSString).deletingPathExtension
        for n in 1...9_999 {
            let candidate = n == 1 ? name : ext.isEmpty ? "\(stem) \(n)" : "\(stem) \(n).\(ext)"
            let url = folder.appending(path: candidate, directoryHint: .notDirectory)
            // Atomic, so another app or transfer cannot take the name in between.
            let fd = open(url.path, O_CREAT | O_EXCL | O_WRONLY, 0o644)
            if fd >= 0 { close(fd); return url }
            guard errno == EEXIST || errno == EISDIR else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        }
        throw POSIXError(.EEXIST)
    }
}

/// Bytes per second over the last three seconds.
struct SpeedMeter {
    private var samples: [(time: TimeInterval, bytes: Int64)] = []
    mutating func add(_ bytes: Int64, at now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Double {
        if let last = samples.last, now - last.time < 0.1, samples.count > 1 { samples[samples.count - 1] = (now, bytes) } else { samples.append((now, bytes)) }
        while samples.count > 2, now - samples[0].time > 3 { samples.removeFirst() }
        let span = now - samples[0].time
        return span > 0.05 ? Double(bytes - samples[0].bytes) / span : 0
    }
}

/// Sends and receives files. Confined to the server queue. Opening files happens on `disk`, because macOS can stop
/// there to ask the person for permission.
final class FileEngine {
    private final class Record {
        var info: FileTransfer
        /// Changes whenever a transfer starts or stops, so late callbacks can tell they are stale.
        var attempt = 0
        var handle: FileHandle?
        var hash = SHA256()
        var speed = SpeedMeter()
        // Sending
        var read: Int64 = 0, inFlight = 0, reading = false
        // Receiving
        var part: URL?
        var folder: URL?
        var photo: PhotoInfo?
        var completion: (@Sendable (URL?) -> Void)?
        init(_ info: FileTransfer) { self.info = info }
    }

    private static let window = 4
    private static let kept = 100
    private unowned let host: HostServer
    private let queue: DispatchQueue
    private let disk = DispatchQueue(label: "app.nearlane.files", qos: .userInitiated)
    private var records: [Record] = []
    private var publishing = false

    var onChange: (@Sendable ([FileTransfer]) -> Void)?
    var saveFolder = FileManager.default.homeDirectoryForCurrentUser.appending(path: "Downloads", directoryHint: .isDirectory)

    init(host: HostServer, queue: DispatchQueue) {
        self.host = host
        self.queue = queue
    }

    // MARK: List

    private func find(_ id: UUID) -> Record? { records.first { $0.info.id == id } }

    private func add(_ record: Record) {
        records.insert(record, at: 0)
        while records.count > Self.kept, let old = records.lastIndex(where: { !$0.info.isRunning }) { records.remove(at: old) }
        publish()
    }

    /// Batches progress, which changes hundreds of times a second.
    private func publish() {
        guard !publishing else { return }
        publishing = true
        queue.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            guard let self else { return }
            self.publishing = false
            self.onChange?(self.records.map(\.info))
        }
    }

    func clear(_ ids: Set<UUID>) {
        records.removeAll { ids.contains($0.info.id) && !$0.info.isRunning }
        publish()
    }

    /// Ends the current attempt and cleans up after it.
    private func finish(_ r: Record, _ state: FileTransfer.State) {
        r.attempt += 1
        r.info.state = state
        r.info.bytesPerSecond = 0
        try? r.handle?.close()
        r.handle = nil
        if let part = r.part { try? FileManager.default.removeItem(at: part); r.part = nil }
        if let done = r.completion { r.completion = nil; done(state == .done ? r.info.url : nil) }
        publish()
        if !r.info.incoming { startNext(r.info.device) }
    }

    private func progress(_ r: Record, _ bytes: Int64) {
        r.info.bytes = bytes
        r.info.bytesPerSecond = r.speed.add(bytes)
        publish()
    }

    private func tell(_ r: Record, _ reason: String) {
        host.session(r.info.device)?.send(.fileCancel, FileStop(transferId: r.info.id.wire, reason: reason))
    }

    private func fail(_ r: Record, _ problem: FileTransfer.Problem, tellPeer: Bool = true) {
        if tellPeer { tell(r, problem.rawValue) }
        finish(r, .failed(problem))
    }

    func cancel(_ id: UUID) {
        guard let r = find(id), r.info.isRunning else { return }
        tell(r, "cancelled")
        finish(r, .cancelled)
    }

    func retry(_ id: UUID) {
        guard let r = find(id), r.info.canRetry else { return }
        // Whoever asked for a special place has been told it failed, so this goes where other files go.
        r.folder = nil
        reset(r)
        if r.info.incoming { ask(r) } else { startNext(r.info.device) }
    }

    private func reset(_ r: Record) {
        r.attempt += 1
        r.info.state = .waiting
        r.info.bytes = 0
        r.info.bytesPerSecond = 0
        r.hash = SHA256()
        r.speed = SpeedMeter()
        r.read = 0; r.inFlight = 0; r.reading = false
        publish()
    }

    func disconnected(_ fp: Fingerprint) {
        for r in records where r.info.device == fp && r.info.isRunning { finish(r, .failed(.disconnected)) }
    }

    // MARK: Sending

    func send(_ file: URL, to fp: Fingerprint) {
        add(Record(FileTransfer(id: UUID(), device: fp, incoming: false, name: file.lastPathComponent, size: 0, url: file)))
        startNext(fp)
    }

    /// One file at a time per phone, oldest first.
    private func startNext(_ fp: Fingerprint) {
        let mine = records.filter { !$0.info.incoming && $0.info.device == fp }
        guard !mine.contains(where: { $0.info.state == .active }),
              let r = mine.last(where: { $0.info.state == .waiting }), let url = r.info.url else { return }
        guard host.session(fp) != nil else { return fail(r, .disconnected, tellPeer: false) }
        r.info.state = .active
        let attempt = r.attempt
        disk.async { [weak self] in
            let opened = Result { try Self.open(url) }
            self?.queue.async {
                guard let self, r.attempt == attempt else { if case .success(let file) = opened { try? file.handle.close() }; return }
                switch opened {
                case .failure(let error): self.fail(r, error is NotAFile ? .folder : .unreadable, tellPeer: false)
                case .success(let file):
                    r.handle = file.handle
                    r.info.size = file.size
                    self.offer(r, attempt)
                }
            }
        }
    }

    private struct NotAFile: Error {}

    private static func open(_ link: URL) throws -> (handle: FileHandle, size: Int64) {
        let url = link.resolvingSymlinksInPath()
        guard try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else { throw NotAFile() }
        let handle = try FileHandle(forReadingFrom: url)
        let size = try handle.seekToEnd()
        try handle.seek(toOffset: 0)
        return (handle, Int64(size))
    }

    private func offer(_ r: Record, _ attempt: Int) {
        let mime = UTType(filenameExtension: (r.info.name as NSString).pathExtension)?.preferredMIMEType ?? "application/octet-stream"
        let offer = FileOffer(transferId: r.info.id.wire, name: r.info.name, size: r.info.size, mimeType: mime)
        // The phone may be waiting for its storage.
        host.request(r.info.device, .fileOffer, offer, timeout: 60) { [weak self] reply in
            guard let self, r.attempt == attempt else { return }
            switch reply?.type {
            case .fileAccept: self.pump(r, attempt)
            case .fileReject: self.fail(r, Self.problem((try? reply?.payload(FileStop.self))?.reason), tellPeer: false)
            default: self.fail(r, .disconnected)
            }
        }
    }

    /// Reads the next chunk while fewer than `window` are on their way out.
    private func pump(_ r: Record, _ attempt: Int) {
        guard r.attempt == attempt, let handle = r.handle, !r.reading else { return }
        if r.read == r.info.size {
            if r.inFlight == 0 { complete(r, attempt) }
            return
        }
        guard r.inFlight < Self.window else { return }
        r.reading = true
        let want = Int(min(Int64(FileChunk.maxData), r.info.size - r.read))
        disk.async { [weak self] in
            let data = try? handle.read(upToCount: want)
            self?.queue.async {
                guard let self, r.attempt == attempt else { return }
                r.reading = false
                // A file that shrank while being sent ends early.
                guard let data, data.count == want, let peer = self.host.session(r.info.device) else { return self.fail(r, .unreadable) }
                r.hash.update(data: data)
                let chunk = FileChunk(id: r.info.id, offset: r.read, data: data)
                r.read += Int64(want)
                r.inFlight += 1
                peer.sendChunk(chunk.body) { [weak self] in
                    guard let self, r.attempt == attempt else { return }
                    r.inFlight -= 1
                    self.progress(r, r.info.bytes + Int64(want))
                    self.pump(r, attempt)
                }
                self.pump(r, attempt)
            }
        }
    }

    private func complete(_ r: Record, _ attempt: Int) {
        let sum = Data(r.hash.finalize()).base64URL
        host.request(r.info.device, .fileComplete, FileComplete(transferId: r.info.id.wire, sha256: sum), timeout: 60) { [weak self] reply in
            guard let self, r.attempt == attempt else { return }
            switch (try? reply?.payload(FileResult.self))?.status {
            case "saved": self.finish(r, .done)
            case let status?: self.fail(r, FileTransfer.Problem(rawValue: status) ?? .saveFailed, tellPeer: false)
            case nil: self.fail(r, .disconnected)
            }
        }
    }

    // MARK: Receiving

    func download(_ photo: PhotoInfo, from fp: Fingerprint, to folder: URL?, completion: (@Sendable (URL?) -> Void)?) {
        let r = Record(FileTransfer(id: UUID(), device: fp, incoming: true, name: FileNames.safe(photo.name), size: photo.size, url: nil))
        r.photo = photo
        r.info.requested = true
        r.folder = folder
        r.completion = completion
        add(r)
        ask(r)
    }

    /// Asks the phone to offer this file, for the first time or again.
    private func ask(_ r: Record) {
        guard let peer = host.session(r.info.device) else { return fail(r, .disconnected, tellPeer: false) }
        if let photo = r.photo {
            peer.send(.photosGet, PhotosGet(id: photo.id, transferId: r.info.id.wire))
        } else {
            peer.send(.fileRetry, FileAccept(transferId: r.info.id.wire))
        }
        let attempt = r.attempt
        queue.asyncAfter(deadline: .now() + 20) { [weak self] in
            if r.attempt == attempt { self?.fail(r, .disconnected) }
        }
    }

    func handle(_ message: IncomingMessage, from fp: Fingerprint) throws {
        switch message.type {
        case .fileOffer: receiveOffer(try message.payload(), re: message.id, from: fp)
        case .fileComplete: receiveComplete(try message.payload(), re: message.id, from: fp)
        case .fileCancel:
            let stop = try message.payload(FileStop.self)
            guard let r = UUID(uuidString: stop.transferId).flatMap(find), r.info.device == fp, r.info.isRunning else { return }
            finish(r, stop.reason == "cancelled" ? .cancelled : .failed(Self.problem(stop.reason)))
        case .fileRetry:
            let id = try message.payload(FileAccept.self).transferId
            if let r = UUID(uuidString: id).flatMap(find), r.info.device == fp, !r.info.incoming, r.info.canRetry { retry(r.info.id) } else {
                host.session(fp)?.send(.fileCancel, FileStop(transferId: id, reason: "gone"))
            }
        default: break
        }
    }

    private func receiveOffer(_ offer: FileOffer, re: String, from fp: Fingerprint) {
        func reject(_ reason: String) {
            host.session(fp)?.send(.fileReject, FileStop(transferId: offer.transferId, reason: reason), re: re)
        }
        guard let id = UUID(uuidString: offer.transferId), offer.size >= 0 else { return reject("bad_request") }
        let r: Record
        if let known = find(id) {
            guard known.info.device == fp, known.info.incoming, known.info.state != .active, known.info.state != .done else { return reject("bad_request") }
            reset(known)
            r = known
        } else {
            r = Record(FileTransfer(id: id, device: fp, incoming: true, name: "", size: 0, url: nil))
            add(r)
        }
        r.info.name = FileNames.safe(offer.name)
        r.info.size = offer.size
        r.info.state = .active
        let folder = r.folder ?? saveFolder, attempt = r.attempt
        disk.async { [weak self] in
            let part = folder.appending(path: ".nearlane-\(id.wire).part", directoryHint: .notDirectory)
            let made = Result {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity
                if let free, Int64(free) < offer.size + 50_000_000 { throw POSIXError(.ENOSPC) }
                let fd = Darwin.open(part.path, O_CREAT | O_TRUNC | O_WRONLY | O_NOFOLLOW, 0o600)
                guard fd >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
                return FileHandle(fileDescriptor: fd, closeOnDealloc: true)
            }
            self?.queue.async {
                guard let self, r.attempt == attempt else {
                    if case .success(let handle) = made { try? handle.close(); try? FileManager.default.removeItem(at: part) }
                    return
                }
                switch made {
                case .success(let handle):
                    r.handle = handle
                    r.part = part
                    self.host.session(fp)?.send(.fileAccept, FileAccept(transferId: offer.transferId), re: re)
                case .failure(let error):
                    let problem = Self.problem(error)
                    reject(problem.rawValue)
                    self.fail(r, problem, tellPeer: false)
                }
            }
        }
    }

    /// Written here on the server queue, so a slow disk slows the network down instead of filling memory.
    func receive(_ body: Data, from fp: Fingerprint) {
        guard let chunk = FileChunk(body), let r = find(chunk.id), r.info.device == fp, r.info.incoming,
              r.info.state == .active, let handle = r.handle else { return }
        guard chunk.offset == r.info.bytes, chunk.offset + Int64(chunk.data.count) <= r.info.size else { return fail(r, .saveFailed) }
        do { try handle.write(contentsOf: chunk.data) } catch { return fail(r, Self.problem(error)) }
        r.hash.update(data: chunk.data)
        progress(r, r.info.bytes + Int64(chunk.data.count))
    }

    private func receiveComplete(_ message: FileComplete, re: String, from fp: Fingerprint) {
        guard let r = UUID(uuidString: message.transferId).flatMap(find), r.info.device == fp, r.info.incoming,
              r.info.state == .active, let part = r.part else { return }
        func answer(_ status: String) {
            host.session(fp)?.send(.fileResult, FileResult(transferId: message.transferId, status: status), re: re)
        }
        guard r.info.bytes == r.info.size, Data(r.hash.finalize()).base64URL == message.sha256 else {
            answer(FileTransfer.Problem.checksum.rawValue)
            return fail(r, .checksum, tellPeer: false)
        }
        do {
            try r.handle?.close()
            r.handle = nil
            var marked = part
            var values = URLResourceValues()
            // As with any download, macOS checks an app or script before it first opens.
            values.quarantineProperties = [kLSQuarantineTypeKey as String: kLSQuarantineTypeOtherDownload as String,
                                           kLSQuarantineAgentNameKey as String: "Nearlane"]
            try? marked.setResourceValues(values)
            chmod(part.path, 0o644)
            let url = try FileNames.claim(r.info.name, in: part.deletingLastPathComponent())
            // Replaces the empty file just claimed.
            guard rename(part.path, url.path) == 0 else {
                let error = errno
                unlink(url.path)
                throw POSIXError(.init(rawValue: error) ?? .EIO)
            }
            r.part = nil
            r.info.url = url
            r.info.name = url.lastPathComponent
            answer("saved")
            finish(r, .done)
        } catch {
            answer("save_failed")
            fail(r, .saveFailed, tellPeer: false)
        }
    }

    // MARK: Problems

    private static func problem(_ reason: String?) -> FileTransfer.Problem { reason.flatMap(FileTransfer.Problem.init) ?? .saveFailed }

    private static func problem(_ error: Error) -> FileTransfer.Problem {
        let codes = sequence(first: error as NSError) { $0.userInfo[NSUnderlyingErrorKey] as? NSError }
        return codes.contains { $0.code == Int(ENOSPC) && $0.domain == NSPOSIXErrorDomain || $0.code == NSFileWriteOutOfSpaceError && $0.domain == NSCocoaErrorDomain }
            ? .noSpace : .saveFailed
    }
}

extension UUID { var wire: String { uuidString.lowercased() } }
