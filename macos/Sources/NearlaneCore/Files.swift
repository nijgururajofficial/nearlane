import CryptoKit
import Foundation
import UniformTypeIdentifiers

public struct FileTransfer: Identifiable, Equatable, Sendable {
    public enum Problem: String, Sendable {
        case disconnected, noSpace = "no_space", checksum = "checksum_mismatch", saveFailed = "save_failed"
        case unreadable, gone, folder, busy, stalled, tooLarge = "too_large", notAllowed = "not_allowed"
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
    /// The connection dropped, and it goes on by itself when both are back.
    public internal(set) var interrupted = false
    /// Saved, but without the mark that makes macOS check a download before it first opens.
    public internal(set) var unmarked = false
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
            let fd = open(url.path, O_CREAT | O_EXCL | O_WRONLY, 0o600)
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

/// In seconds. Tests use shorter ones.
public struct FileTimeouts: Sendable {
    /// For the phone to offer something this Mac asked for, while nothing else arrives from it.
    public var ask: TimeInterval
    /// Without any data in the middle of a file.
    public var stall: TimeInterval
    /// What a dropped connection left unfinished is kept this long.
    public var keep: TimeInterval
    public init(ask: TimeInterval = 20, stall: TimeInterval = 60, keep: TimeInterval = 1_800) {
        self.ask = ask; self.stall = stall; self.keep = keep
    }
}

/// Sends and receives files. Confined to the server queue. Opening files happens on `disk`, because macOS can stop
/// there to ask the person for permission.
final class FileEngine {
    /// The beginning of a file whose connection dropped.
    private struct Partial { let url: URL, bytes: Int64, hash: SHA256 }

    private final class Record {
        var info: FileTransfer
        /// Changes whenever a transfer starts or stops, so late callbacks can tell they are stale.
        var attempt = 0
        var handle: FileHandle?
        var hash = SHA256()
        var speed = SpeedMeter()
        // Sending
        var read: Int64 = 0, inFlight = 0, reading = false
        /// How far it ever got, and how many times in a row it got no further.
        var best: Int64 = 0, stuck = 0
        // Receiving
        var part: URL?
        var partial: Partial?
        /// The sender says it can go on from the middle.
        var resumable = false
        /// The sender may still find that its file has changed, and begin again.
        var mayRestart = false
        var lastData: TimeInterval = 0
        /// Cancelled on this Mac, so only this Mac can bring it back.
        var cancelledHere = false
        var asked = false
        var folder: URL?
        var photo: PhotoInfo?
        var completion: (@Sendable (URL?) -> Void)?
        init(_ info: FileTransfer) { self.info = info }
    }

    private static let window = 4
    private static let kept = 100
    static let maxSize: Int64 = 1 << 40
    /// Left free on the disk.
    private static let spare: Int64 = 50_000_000
    /// Files arriving at once from one phone. Nearlane on Android sends one at a time.
    private static let maxIncoming = 3
    /// Photos asked for at once. The rest wait here, where waiting can't time out.
    private static let maxAsked = 2
    private static let maxStuck = 5
    /// Slowest a sender is expected to check what an earlier attempt delivered, in bytes per second.
    private static let checkSpeed = 20_000_000.0
    private unowned let host: HostServer
    private let queue: DispatchQueue
    private let timeouts: FileTimeouts
    private let disk = DispatchQueue(label: "app.nearlane.files", qos: .userInitiated)
    private var records: [Record] = []
    /// When a file last arrived from each phone.
    private var lastData: [Fingerprint: TimeInterval] = [:]
    private var publishing = false
    private var quitting = false

    var onChange: (@Sendable ([FileTransfer]) -> Void)?
    var saveFolder = FileManager.default.homeDirectoryForCurrentUser.appending(path: "Downloads", directoryHint: .isDirectory)

    init(host: HostServer, queue: DispatchQueue, timeouts: FileTimeouts) {
        self.host = host
        self.queue = queue
        self.timeouts = timeouts
    }

    private static var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    // MARK: List

    private func find(_ id: UUID) -> Record? { records.first { $0.info.id == id } }

    private func add(_ record: Record) {
        records.insert(record, at: 0)
        while records.count > Self.kept, let old = records.lastIndex(where: { !$0.info.isRunning }) { dropPartial(records.remove(at: old)) }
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
        let gone = records.filter { ids.contains($0.info.id) && !$0.info.isRunning }
        gone.forEach { $0.attempt += 1; dropPartial($0) }
        records.removeAll { r in gone.contains { $0 === r } }
        publish()
    }

    private func dropPartial(_ r: Record) {
        if let partial = r.partial { try? FileManager.default.removeItem(at: partial.url); r.partial = nil }
    }

    /// Ends the current attempt and cleans up after it.
    private func finish(_ r: Record, _ state: FileTransfer.State, startsNext: Bool = true) {
        r.attempt += 1
        r.info.state = state
        r.info.bytesPerSecond = 0
        r.info.interrupted = false
        try? r.handle?.close()
        r.handle = nil
        if let part = r.part { try? FileManager.default.removeItem(at: part); r.part = nil }
        dropPartial(r)
        // Whoever asked for a special place is told how it ended, so a later attempt goes where other files go.
        r.folder = nil
        if let done = r.completion { r.completion = nil; done(state == .done ? r.info.url : nil) }
        publish()
        if startsNext { r.info.incoming ? askNext(r.info.device) : startNext(r.info.device) }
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
        guard let r = find(id), r.info.isRunning || r.info.interrupted else { return }
        tell(r, "cancelled")
        r.cancelledHere = true
        finish(r, .cancelled)
    }

    func retry(_ id: UUID) {
        guard let r = find(id), r.info.canRetry else { return }
        r.stuck = 0
        reset(r)
        if !r.info.incoming { return startNext(r.info.device) }
        guard r.photo == nil else { return askNext(r.info.device) }
        guard let peer = host.session(r.info.device) else { return fail(r, .disconnected, tellPeer: false) }
        peer.send(.fileRetry, FileAccept(transferId: r.info.id.wire))
        awaitOffer(r)
    }

    /// Keeps what has arrived so far, in case the sender can go on from there.
    private func reset(_ r: Record) {
        r.attempt += 1
        r.info.state = .waiting
        r.info.interrupted = false
        r.info.bytes = 0
        r.info.bytesPerSecond = 0
        r.hash = SHA256()
        r.speed = SpeedMeter()
        r.read = 0; r.inFlight = 0; r.reading = false
        r.cancelledHere = false; r.asked = false; r.mayRestart = false
        publish()
    }

    // MARK: Connection

    /// Unfinished transfers wait for the phone if it `comesBack`.
    func disconnected(_ fp: Fingerprint, comesBack: Bool) {
        lastData[fp] = nil
        let mine = records.filter { $0.info.device == fp }
        for r in mine where r.info.isRunning {
            // Someone is waiting for an answer to a drag, and can't wait for a phone that may stay away.
            let goesOn = comesBack && !quitting && r.completion == nil && (!r.info.incoming || r.resumable || r.photo != nil)
            if goesOn { interrupt(r) } else { finish(r, .failed(.disconnected), startsNext: false) }
        }
        if !comesBack { mine.forEach { dropPartial($0); $0.info.interrupted = false } }
        publish()
    }

    private func interrupt(_ r: Record) {
        r.attempt += 1
        try? r.handle?.close()
        r.handle = nil
        if let part = r.part {
            if r.resumable, r.info.bytes > 0 { r.partial = Partial(url: part, bytes: r.info.bytes, hash: r.hash) } else { try? FileManager.default.removeItem(at: part) }
            r.part = nil
        }
        r.info.state = .failed(.disconnected)
        r.info.interrupted = true
        r.info.bytesPerSecond = 0
        let attempt = r.attempt
        queue.asyncAfter(deadline: .now() + timeouts.keep) { [weak self] in
            guard let self, r.attempt == attempt else { return }
            self.dropPartial(r)
            r.info.interrupted = false
            self.publish()
        }
    }

    func connected(_ fp: Fingerprint) {
        for r in records where r.info.device == fp && r.info.interrupted {
            if !r.info.incoming {
                if r.info.bytes > r.best { r.best = r.info.bytes; r.stuck = 0 } else { r.stuck += 1 }
                if r.stuck > Self.maxStuck { r.info.interrupted = false } else { reset(r) }
            } else if r.photo != nil, r.partial == nil {
                reset(r)
            } else {
                // The phone offers it again, unless Nearlane was restarted there.
                let attempt = r.attempt
                queue.asyncAfter(deadline: .now() + timeouts.ask) { [weak self] in
                    guard let self, r.attempt == attempt, r.info.interrupted else { return }
                    if r.photo != nil { self.reset(r); self.askNext(fp) } else { r.info.interrupted = false; self.publish() }
                }
            }
        }
        startNext(fp)
        askNext(fp)
        publish()
    }

    /// Nothing unfinished stays behind.
    func quit() {
        quitting = true
        for r in records { if r.info.isRunning { finish(r, .failed(.disconnected), startsNext: false) } else { dropPartial(r) } }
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
        let offer = FileOffer(transferId: r.info.id.wire, name: r.info.name, size: r.info.size, mimeType: mime, resume: true)
        // The phone may be waiting for its storage.
        host.request(r.info.device, .fileOffer, offer, timeout: 60) { [weak self] reply in
            guard let self, r.attempt == attempt else { return }
            switch reply?.type {
            case .fileAccept:
                guard let accept = try? reply?.payload(FileAccept.self), let offset = accept.offset, let sum = accept.sha256,
                      offset > 0, offset <= r.info.size, let handle = r.handle else { return self.pump(r, attempt) }
                self.check(r, attempt, handle, SHA256(), done: 0, of: offset, sum)
            case .fileReject: self.finish(r, Self.ending((try? reply?.payload(FileStop.self))?.reason))
            default: self.fail(r, .disconnected)
            }
        }
    }

    /// Goes on from `offset` if the file still begins with what the phone has, or else from the beginning.
    private func check(_ r: Record, _ attempt: Int, _ handle: FileHandle, _ hash: SHA256, done: Int64, of offset: Int64, _ sum: String) {
        let want = Int(min(offset - done, 8 << 20))
        disk.async { [weak self] in
            var hash = hash
            let read = autoreleasepool { () -> Bool in
                guard let data = try? handle.read(upToCount: want), data.count == want else { return false }
                hash.update(data: data)
                return true
            }
            let same = read && done + Int64(want) == offset ? Data(hash.finalize()).base64URL == sum : nil
            if !read || same == false { try? handle.seek(toOffset: 0) }
            self?.queue.async { [hash] in
                guard let self, r.attempt == attempt else { return }
                if read, same == nil { return self.check(r, attempt, handle, hash, done: done + Int64(want), of: offset, sum) }
                if same == true {
                    r.hash = hash
                    r.read = offset
                    r.info.bytes = offset
                    self.publish()
                }
                self.pump(r, attempt)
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
                guard let data, data.count == want else { return self.fail(r, .unreadable) }
                guard let peer = self.host.session(r.info.device) else { return }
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
        askNext(fp)
    }

    /// Asks for photos a few at a time, oldest first. The phone sends them one by one.
    private func askNext(_ fp: Fingerprint) {
        let mine = records.filter { $0.info.device == fp && $0.photo != nil }
        var asked = mine.filter { $0.info.state == .active || $0.info.state == .waiting && $0.asked }.count
        for r in mine.reversed() where asked < Self.maxAsked && r.info.state == .waiting && !r.asked {
            guard let photo = r.photo else { continue }
            guard let peer = host.session(fp) else { return fail(r, .disconnected, tellPeer: false) }
            r.asked = true
            asked += 1
            peer.send(.photosGet, PhotosGet(id: photo.id, transferId: r.info.id.wire))
            awaitOffer(r)
        }
    }

    /// Gives up on something asked for when the phone neither offers it nor sends anything else.
    private func awaitOffer(_ r: Record) {
        let attempt = r.attempt, fp = r.info.device
        queue.asyncAfter(deadline: .now() + timeouts.ask) { [weak self] in
            guard let self, r.attempt == attempt else { return }
            let busy = self.records.contains { $0.info.device == fp && $0.info.incoming && $0.info.state == .active }
                || self.lastData[fp].map { Self.now - $0 < self.timeouts.ask } == true
            if busy { self.awaitOffer(r) } else { self.fail(r, .disconnected) }
        }
    }

    func handle(_ message: IncomingMessage, from fp: Fingerprint) throws {
        switch message.type {
        case .fileOffer: receiveOffer(try message.payload(), re: message.id, from: fp)
        case .fileComplete: receiveComplete(try message.payload(), re: message.id, from: fp)
        case .fileCancel:
            let stop = try message.payload(FileStop.self)
            guard let r = UUID(uuidString: stop.transferId).flatMap(find), r.info.device == fp, r.info.isRunning else { return }
            finish(r, Self.ending(stop.reason))
        case .fileRetry:
            let id = try message.payload(FileAccept.self).transferId
            if let r = UUID(uuidString: id).flatMap(find), r.info.device == fp, !r.info.incoming, r.info.state != .done {
                // Already on its way otherwise.
                if r.info.canRetry { retry(r.info.id) }
            } else {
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
        guard offer.size <= Self.maxSize else { return reject(FileTransfer.Problem.tooLarge.rawValue) }
        let known = find(id)
        if let known {
            guard known.info.device == fp, known.info.incoming, known.info.state != .active, known.info.state != .done else { return reject("bad_request") }
            // Cancelled here, or a photo nobody is waiting for any more.
            if known.cancelledHere || known.photo != nil && known.info.state != .waiting && !known.info.interrupted { return reject("cancelled") }
        }
        let arriving = records.filter { $0.info.incoming && $0.info.state == .active }
        guard arriving.filter({ $0.info.device == fp }).count < Self.maxIncoming else { return reject(FileTransfer.Problem.busy.rawValue) }
        // The disk still counts this as free.
        let promised = arriving.reduce(Int64(0)) { $0 + $1.info.size - $1.info.bytes }
        let r = known ?? Record(FileTransfer(id: id, device: fp, incoming: true, name: "", size: 0, url: nil))
        if known == nil { add(r) } else { reset(r) }
        r.info.name = FileNames.safe(offer.name)
        r.info.size = offer.size
        r.info.state = .active
        r.resumable = offer.resume == true
        if !r.resumable || r.partial.map({ $0.bytes > offer.size }) == true { dropPartial(r) }
        let folder = r.folder ?? saveFolder, attempt = r.attempt, earlier = r.partial
        disk.async { [weak self] in
            let part = folder.appending(path: ".nearlane-\(id.wire).part", directoryHint: .notDirectory)
            var goesOn = false
            let made = Result {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let free = try folder.resourceValues(forKeys: [.volumeAvailableCapacityKey]).volumeAvailableCapacity
                if let free, Int64(free) - Self.spare - promised < offer.size - (earlier?.bytes ?? 0) { throw POSIXError(.ENOSPC) }
                if let earlier, let handle = Self.reopen(earlier) { goesOn = true; return handle }
                let fd = Darwin.open(part.path, O_CREAT | O_TRUNC | O_WRONLY | O_NOFOLLOW, 0o600)
                guard fd >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
                return FileHandle(fileDescriptor: fd, closeOnDealloc: true)
            }
            self?.queue.async { [goesOn] in
                guard let self, r.attempt == attempt else {
                    if case .success(let handle) = made { try? handle.close(); if !goesOn { try? FileManager.default.removeItem(at: part) } }
                    return
                }
                switch made {
                case .success(let handle):
                    r.handle = handle
                    var accept = FileAccept(transferId: offer.transferId)
                    var allowance = self.timeouts.stall
                    if goesOn, let earlier {
                        r.part = earlier.url
                        r.hash = earlier.hash
                        r.info.bytes = earlier.bytes
                        r.mayRestart = true
                        accept.offset = earlier.bytes
                        accept.sha256 = Data(earlier.hash.finalize()).base64URL
                        // The sender first reads all of that again.
                        allowance += Double(earlier.bytes) / Self.checkSpeed
                        self.publish()
                    } else {
                        r.part = part
                        if let earlier, earlier.url != part { try? FileManager.default.removeItem(at: earlier.url) }
                    }
                    r.partial = nil
                    self.host.session(fp)?.send(.fileAccept, accept, re: re)
                    r.lastData = Self.now
                    self.watch(r, attempt, allowance)
                case .failure(let error):
                    let problem = Self.problem(error)
                    reject(problem.rawValue)
                    self.fail(r, problem, tellPeer: false)
                }
            }
        }
    }

    /// The unfinished file, ready for more, if nothing has touched it.
    private static func reopen(_ partial: Partial) -> FileHandle? {
        let fd = Darwin.open(partial.url.path, O_WRONLY | O_NOFOLLOW)
        guard fd >= 0 else { return nil }
        guard lseek(fd, 0, SEEK_END) == partial.bytes else { close(fd); return nil }
        return FileHandle(fileDescriptor: fd, closeOnDealloc: true)
    }

    /// Frees the space and the place in line when a sender goes quiet in the middle of a file.
    private func watch(_ r: Record, _ attempt: Int, _ allowance: TimeInterval) {
        queue.asyncAfter(deadline: .now() + allowance) { [weak self] in
            guard let self, r.attempt == attempt else { return }
            let left = self.timeouts.stall - (Self.now - r.lastData)
            if left > 0 { self.watch(r, attempt, left) } else { self.fail(r, .stalled) }
        }
    }

    /// Written here on the server queue, so a slow disk slows the network down instead of filling memory.
    func receive(_ body: Data, from fp: Fingerprint) {
        guard let chunk = FileChunk(body), let r = find(chunk.id), r.info.device == fp, r.info.incoming,
              r.info.state == .active, let handle = r.handle else { return }
        do {
            if chunk.offset == 0, r.mayRestart {
                try handle.truncate(atOffset: 0)
                r.hash = SHA256()
                r.info.bytes = 0
            }
            r.mayRestart = false
            guard chunk.offset == r.info.bytes, Int64(chunk.data.count) <= r.info.size - chunk.offset else { return fail(r, .saveFailed) }
            try handle.write(contentsOf: chunk.data)
        } catch { return fail(r, Self.problem(error)) }
        r.hash.update(data: chunk.data)
        r.lastData = Self.now
        lastData[fp] = r.lastData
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
            do { try marked.setResourceValues(values) } catch { r.info.unmarked = true }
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

    private static func ending(_ reason: String?) -> FileTransfer.State { reason == "cancelled" ? .cancelled : .failed(problem(reason)) }

    private static func problem(_ error: Error) -> FileTransfer.Problem {
        let codes = sequence(first: error as NSError) { $0.userInfo[NSUnderlyingErrorKey] as? NSError }
        return codes.contains { $0.code == Int(ENOSPC) && $0.domain == NSPOSIXErrorDomain || $0.code == NSFileWriteOutOfSpaceError && $0.domain == NSCocoaErrorDomain }
            ? .noSpace : .saveFailed
    }
}

extension UUID { var wire: String { uuidString.lowercased() } }
