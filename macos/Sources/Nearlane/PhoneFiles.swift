import AppKit
import NearlaneCore
import SwiftUI

/// Files going either way, and the phone's recent photos.
///
/// Never log file names.
@MainActor
final class PhoneFiles: ObservableObject {
    struct Album: Equatable {
        /// `all`, `limited` or `none`, as set on the phone.
        var access: String
        var photos: [PhotoInfo]
        var complete: Bool
    }

    /// Newest first. In memory only.
    @Published private(set) var transfers: [FileTransfer] = []
    @Published private(set) var albums: [Fingerprint: Album] = [:]
    /// Phones that did not answer the last request for photos.
    @Published private(set) var albumProblems: Set<Fingerprint> = []
    @Published var saveFolder = PhoneFiles.savedFolder {
        didSet {
            UserDefaults.standard.set(saveFolder.path, forKey: Self.folderKey)
            server?.setSaveFolder(saveFolder)
        }
    }

    /// A file has arrived in either direction, now or in an earlier run.
    @Published private(set) var everSent = UserDefaults.standard.bool(forKey: "everSentFile") {
        didSet { UserDefaults.standard.set(everSent, forKey: "everSentFile") }
    }

    var debugLog: EventLog?
    var notifications: PhoneNotifications?
    var server: HostServer? {
        didSet {
            server?.onTransfers = { [weak self] new in DispatchQueue.main.async { self?.update(new) } }
            server?.setSaveFolder(saveFolder)
        }
    }

    private static let folderKey = "saveFolder"
    private static let page = 60
    private static let previewPixels = 2_048
    private static var savedFolder: URL {
        UserDefaults.standard.string(forKey: folderKey).map { URL(filePath: $0, directoryHint: .isDirectory) } ?? .downloadsDirectory
    }

    private var loading: Set<Fingerprint> = []
    private var changedWhileLoading: Set<Fingerprint> = []
    private let images = NSCache<NSString, NSImage>()
    /// Photos dragged out are downloaded to one place and moved to another.
    private var moved: [URL: URL] = [:]
    private var activity: NSObjectProtocol?

    init() { images.totalCostLimit = 200_000_000 }

    // MARK: Transfers

    private func update(_ new: [FileTransfer]) {
        let before = Dictionary(transfers.map { ($0.id, $0.state) }, uniquingKeysWith: { a, _ in a })
        transfers = new
        for transfer in new where transfer.incoming && !transfer.requested && transfer.state == .done && before[transfer.id] != .done {
            notifications?.show(transfer)
        }
        for transfer in new where !transfer.isRunning && (before[transfer.id] == .waiting || before[transfer.id] == .active || before[transfer.id] == nil) {
            debugLog?.add("transfer_ended", .flag("incoming", transfer.incoming), .code("state", Self.outcome(transfer.state)))
            if transfer.state == .done, !everSent { everSent = true }
        }
        // Without this, macOS slows down an app whose windows are all closed.
        if new.contains(where: \.isRunning) {
            if activity == nil { activity = ProcessInfo.processInfo.beginActivity(options: .userInitiated, reason: "Transferring files") }
        } else if let running = activity {
            ProcessInfo.processInfo.endActivity(running)
            activity = nil
        }
    }

    /// Queues files. Returns false if there was nothing to send, such as a dragged web link.
    @discardableResult
    func send(_ urls: [URL], to device: Fingerprint) -> Bool {
        let files = urls.filter(\.isFileURL)
        files.forEach { server?.sendFile(device, $0) }
        return !files.isEmpty
    }

    func cancel(_ transfer: FileTransfer) { server?.cancelTransfer(transfer.id) }
    func retry(_ transfer: FileTransfer) { server?.retryTransfer(transfer.id) }
    /// Takes finished transfers off the list. The files stay.
    func clear(_ gone: [FileTransfer]) { server?.clearTransfers(Set(gone.map(\.id))) }

    /// Where the file is on this Mac, unless it has been moved or deleted since.
    func location(_ transfer: FileTransfer) -> URL? {
        guard let url = transfer.url.map({ moved[$0] ?? $0 }) else { return nil }
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    func reveal(_ transfer: FileTransfer) {
        if let url = location(transfer) { NSWorkspace.shared.activateFileViewerSelecting([url]) }
    }

    func chooseSaveFolder() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.canCreateDirectories = true
        panel.directoryURL = saveFolder
        panel.prompt = "Choose"
        panel.message = "Files from your phone will be saved here."
        if panel.runModal() == .OK, let url = panel.url { saveFolder = url }
    }

    private static func outcome(_ state: FileTransfer.State) -> StaticString {
        switch state {
        case .waiting, .active: "running"
        case .done: "done"
        case .cancelled: "cancelled"
        case .failed(let problem):
            switch problem {
            case .disconnected: "failed_disconnected"
            case .noSpace: "failed_no_space"
            case .checksum: "failed_checksum"
            case .saveFailed: "failed_save"
            case .unreadable: "failed_unreadable"
            case .gone: "failed_gone"
            case .folder: "failed_folder"
            case .busy: "failed_busy"
            case .stalled: "failed_stalled"
            case .tooLarge: "failed_too_large"
            case .notAllowed: "failed_not_allowed"
            }
        }
    }

    static func describe(_ t: FileTransfer) -> String {
        func size(_ bytes: Int64) -> String { bytes.formatted(.byteCount(style: .file)) }
        switch t.state {
        case .waiting: return "Waiting"
        case .active:
            let speed = t.bytesPerSecond > 0 ? ", \(size(Int64(t.bytesPerSecond)))/s" : ""
            return "\(size(t.bytes)) of \(size(t.size))\(speed)"
        case .done:
            let what = "\(t.incoming ? "From" : "To") phone, \(size(t.size)), \(t.started.formatted(date: .omitted, time: .shortened))"
            return t.unmarked ? "\(what). macOS won't check this one before it opens, so open it only if you trust it." : what
        case .failed where t.interrupted: return "The connection dropped. It continues when your phone is back."
        case .cancelled: return "Cancelled"
        case .failed(let problem):
            switch problem {
            case .disconnected: return "The connection dropped"
            case .noSpace: return t.incoming ? "Not enough space on this Mac" : "Not enough space on the phone"
            case .checksum: return "The file was damaged on the way"
            case .saveFailed: return t.incoming ? "Couldn't save to the chosen folder" : "The phone couldn't save the file"
            case .unreadable: return "The file couldn't be read"
            case .gone: return "No longer on the phone"
            case .folder: return "Folders can't be sent. Compress it first."
            case .busy: return "Too many files at once. Try again in a moment."
            case .stalled: return "The phone stopped sending"
            case .tooLarge: return "Too large to send"
            case .notAllowed: return "Turned off on the phone, in Nearlane's settings"
            }
        }
    }

    // MARK: Photos

    /// Loads the newest photos, or the next ones when `more` is true.
    func loadPhotos(_ device: Fingerprint, more: Bool = false) {
        guard let server else { return }
        guard !loading.contains(device) else { if !more { changedWhileLoading.insert(device) }; return }
        let old = albums[device]
        if more, old?.complete != false { return }
        let offset = more ? old?.photos.count ?? 0 : 0
        let limit = more ? Self.page : min(200, max(Self.page, old?.photos.count ?? 0))
        loading.insert(device)
        server.listPhotos(device, offset: offset, limit: limit) { [weak self] result in
            Task { @MainActor in self?.loaded(result, device, after: more ? old?.photos ?? [] : [], limit: limit) }
        }
    }

    private func loaded(_ result: PhotosListResult?, _ device: Fingerprint, after earlier: [PhotoInfo], limit: Int) {
        loading.remove(device)
        if let result {
            albumProblems.remove(device)
            // A new photo moves the others along, so the next page can repeat some.
            let known = Set(earlier.map(\.id))
            albums[device] = Album(access: result.access, photos: earlier + result.photos.filter { !known.contains($0.id) },
                                   complete: result.photos.count < limit)
        } else { albumProblems.insert(device) }
        if changedWhileLoading.remove(device) != nil { loadPhotos(device) }
    }

    /// The phone's pictures or its permission changed. Only matters once someone has looked at them.
    func photosChanged(_ device: Fingerprint) {
        if albums[device] != nil || albumProblems.contains(device) || loading.contains(device) { loadPhotos(device) }
    }

    func thumbnail(_ photo: PhotoInfo, on device: Fingerprint) async -> NSImage? { await image(photo, device, 320) }
    func preview(_ photo: PhotoInfo, on device: Fingerprint) async -> NSImage? { await image(photo, device, Self.previewPixels) }

    func cachedThumbnail(_ photo: PhotoInfo, on device: Fingerprint) -> NSImage? { images.object(forKey: Self.key(photo, device, 320) as NSString) }

    /// The size is part of the key because editing a photo keeps its ID.
    private static func key(_ photo: PhotoInfo, _ device: Fingerprint, _ pixels: Int) -> String { "\(device)|\(photo.id)|\(photo.size)|\(pixels)" }

    private func image(_ photo: PhotoInfo, _ device: Fingerprint, _ pixels: Int) async -> NSImage? {
        let key = Self.key(photo, device, pixels)
        if let known = images.object(forKey: key as NSString) { return known }
        let waiter = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { done in
                guard server != nil, !Task.isCancelled else { return done.resume(returning: nil) }
                fetches[key, default: Fetch(device: device, id: photo.id, pixels: pixels)].waiters[waiter] = done
                if fetches[key]?.running == false {
                    queued.removeAll { $0 == key }
                    queued.append(key)
                }
                fetchNext()
            }
        } onCancel: {
            Task { @MainActor in self.stopWaiting(waiter, for: key) }
        }
    }

    /// One picture being fetched, however many views want it.
    private struct Fetch {
        let device: Fingerprint, id: String, pixels: Int
        var running = false
        var waiters: [UUID: CheckedContinuation<NSImage?, Never>] = [:]
    }
    private var fetches: [String: Fetch] = [:]
    /// Newest last.
    private var queued: [String] = []
    private static let maxFetches = 6

    /// Newest first, because that is what is on screen after scrolling.
    private func fetchNext() {
        while fetches.values.filter(\.running).count < Self.maxFetches, let key = queued.popLast() {
            guard let fetch = fetches[key], let server else { continue }
            fetches[key]?.running = true
            server.fetchPhotoImage(fetch.device, id: fetch.id, maxPixels: fetch.pixels) { [weak self] data in
                Task { @MainActor in self?.fetched(key, data) }
            }
        }
    }

    private func fetched(_ key: String, _ data: Data?) {
        let image = data.flatMap(NSImage.init(data:))
        if let image { images.setObject(image, forKey: key as NSString, cost: Int(image.size.width * image.size.height) * 4) }
        fetches.removeValue(forKey: key)?.waiters.values.forEach { $0.resume(returning: image) }
        fetchNext()
    }

    /// The view scrolled away.
    private func stopWaiting(_ waiter: UUID, for key: String) {
        guard let done = fetches[key]?.waiters.removeValue(forKey: waiter) else { return }
        done.resume(returning: nil)
        if let fetch = fetches[key], !fetch.running, fetch.waiters.isEmpty {
            fetches[key] = nil
            queued.removeAll { $0 == key }
        }
    }

    /// Copies originals to the save folder.
    func download(_ photos: [PhotoInfo], from device: Fingerprint) { photos.forEach { server?.downloadPhoto(device, $0) } }

    /// Fetches an original for a drag. `target` is the place the receiving app chose.
    func deliver(_ photo: PhotoInfo, from device: Fingerprint, to target: URL) async throws {
        guard let server else { throw CocoaError(.fileReadUnknown) }
        let folder = FileManager.default.temporaryDirectory.appending(path: "Nearlane-\(UUID().uuidString)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: folder) }
        let file = await withCheckedContinuation { done in server.downloadPhoto(device, photo, to: folder) { done.resume(returning: $0) } }
        guard let file else { throw CocoaError(.fileReadUnknown) }
        // Fails rather than replacing something that is already there.
        try await Task.detached { try FileManager.default.moveItem(at: file, to: target) }.value
        moved[file] = target
    }

    // MARK: Phones

    func connectedDevicesChanged(_ connected: Set<Fingerprint>) {
        albums = albums.filter { connected.contains($0.key) }
        albumProblems.formIntersection(connected)
    }

    func forget(_ device: Fingerprint) {
        clear(transfers.filter { $0.device == device })
        images.removeAllObjects()
    }
}
