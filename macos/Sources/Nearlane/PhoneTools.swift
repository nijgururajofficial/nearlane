import AppKit
import NearlaneCore
import SwiftUI

/// Something a phone sent to this Mac on purpose. Kept in memory only.
struct ReceivedText: Identifiable, Equatable {
    let id = UUID()
    let device: Fingerprint
    let text: String
    let date = Date()
    let link: URL?

    init(device: Fingerprint, text: String) {
        self.device = device
        self.text = text
        link = WebLink.first(in: text)
    }
}

/// Clipboard, links, device status and ringing.
///
/// Never log clipboard or shared text.
@MainActor
final class PhoneTools: ObservableObject {
    enum Ring: Equatable { case asking, ringing, failed(String) }

    @Published private(set) var status: [Fingerprint: DeviceStatus] = [:]
    @Published private(set) var rings: [Fingerprint: Ring] = [:]
    @Published private(set) var sounds: [Fingerprint: SoundState] = [:]
    @Published private(set) var soundProblems: [Fingerprint: String] = [:]
    @Published private(set) var received: [ReceivedText] = []
    @Published private(set) var wallpapers: [Fingerprint: PhoneWallpaper] = [:]
    let clipboard = ClipboardSync()
    let wallpaper = MacWallpaper()

    var server: HostServer? { didSet { clipboard.server = server; wallpaper.server = server } }
    var notifications: PhoneNotifications?

    func handle(_ event: ToolEvent) {
        switch event {
        case .clipboard(_, let push): clipboard.receive(push)
        case .status(let device, let new): status[device] = new
        case .sound(let device, let new):
            confirmedSounds[device] = new
            // Don't let an answer to an earlier click undo what is showing for a later one.
            guard soundChanges[device] == nil, !soundsInFlight.contains(device) else { return }
            sounds[device] = new
            soundProblems[device] = nil
        case .ringing(let device, let on): rings[device] = on ? .ringing : nil
        case .wallpaper(let device, let new): show(new, on: device)
        case .photosChanged, .videoOffered, .video: break
        case .shared(let device, let text):
            let item = ReceivedText(device: device, text: text)
            received.insert(item, at: 0)
            if received.count > 20 { received.removeLast() }
            notifications?.show(item)
        }
    }

    /// Status is only worth showing while it is live.
    func connectedDevicesChanged(_ connected: Set<Fingerprint>) {
        status = status.filter { connected.contains($0.key) }
        rings = rings.filter { connected.contains($0.key) }
        sounds = sounds.filter { connected.contains($0.key) }
        soundProblems = soundProblems.filter { connected.contains($0.key) }
        confirmedSounds = confirmedSounds.filter { connected.contains($0.key) }
        soundChanges = soundChanges.filter { connected.contains($0.key) }
        clipboard.hasPhone = !connected.isEmpty
        wallpaper.hasPhone = !connected.isEmpty
    }

    func forget(_ device: Fingerprint) { wallpapers[device] = nil }

    // MARK: Wallpaper

    private func show(_ new: WallpaperState, on device: Fingerprint) {
        let old = wallpapers[device]
        // Keep the old picture until the new one is here.
        wallpapers[device] = PhoneWallpaper(hash: new.hash, colors: new.colors.prefix(3).compactMap(Color.init(wire:)),
                                            image: new.hash == nil ? nil : old?.image)
        guard let hash = new.hash, hash != old?.hash || old?.image == nil else { return }
        server?.fetchWallpaper(device, hash: hash) { [weak self] jpeg in
            let image = jpeg.flatMap { CGImageSourceCreateWithData($0 as CFData, nil) }.flatMap { MacWallpaper.thumbnail($0) }
            Task { @MainActor in
                guard let self, self.wallpapers[device]?.hash == hash else { return }
                self.wallpapers[device]?.image = image.map { NSImage(cgImage: $0, size: .zero) }
            }
        }
    }

    private func allows(_ feature: PhoneFeature, _ device: Fingerprint) -> Bool { status[device]?.allows(feature) != false }

    // MARK: Ring

    func ring(_ device: Fingerprint, _ on: Bool) {
        guard !on || allows(.ring, device) else { return rings[device] = .failed("It's turned off on the phone.") }
        rings[device] = on ? .asking : nil
        server?.ring(device, on) { [weak self] ringing in
            Task { @MainActor in
                guard on else { return }
                switch ringing {
                case true?: self?.rings[device] = .ringing
                case false?: self?.rings[device] = .failed("The phone couldn't play a sound.")
                case nil: self?.rings[device] = .failed("The phone didn't answer.")
                }
            }
        }
    }

    // MARK: Sound

    /// What was asked for and not sent yet.
    private struct SoundChange { var mode: SoundMode?, doNotDisturb: Bool? }
    private var soundChanges: [Fingerprint: SoundChange] = [:]
    private var soundTimers: [Fingerprint: Task<Void, Never>] = [:]
    private var soundsInFlight: Set<Fingerprint> = []
    /// What the phone last said, while `sounds` may already show what was asked for.
    private var confirmedSounds: [Fingerprint: SoundState] = [:]

    /// Shown at once and sent after a short pause, so clicking through the modes sends only the last one.
    func setSound(_ device: Fingerprint, mode: SoundMode? = nil, doNotDisturb: Bool? = nil) {
        guard sounds[device] != nil else { return }
        if let mode { sounds[device]?.mode = mode; soundChanges[device, default: .init()].mode = mode }
        if let doNotDisturb { sounds[device]?.doNotDisturb = doNotDisturb; soundChanges[device, default: .init()].doNotDisturb = doNotDisturb }
        soundProblems[device] = nil
        soundTimers[device]?.cancel()
        soundTimers[device] = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(450))
            if !Task.isCancelled { self?.sendSound(device) }
        }
    }

    private func sendSound(_ device: Fingerprint) {
        guard !soundsInFlight.contains(device), let change = soundChanges.removeValue(forKey: device) else { return }
        soundsInFlight.insert(device)
        server?.setSound(device, mode: change.mode, doNotDisturb: change.doNotDisturb) { [weak self] now in
            Task { @MainActor in self?.soundAnswered(device, change, now) }
        }
    }

    private func soundAnswered(_ device: Fingerprint, _ change: SoundChange, _ now: SoundState?) {
        soundsInFlight.remove(device)
        guard sounds[device] != nil else { return }
        if let now { confirmedSounds[device] = now }
        // Something newer was asked for meanwhile. Its timer may already have run.
        if soundChanges[device] != nil { return sendSound(device) }
        sounds[device] = confirmedSounds[device]
        guard let now else { soundProblems[device] = allows(.sound, device) ? "The phone didn't answer." : "It's turned off on the phone."; return }
        if change.doNotDisturb == false, now.doNotDisturb, now.mode == .silent {
            soundProblems[device] = "This phone keeps Do Not Disturb on while silent."
        } else if (change.mode ?? now.mode) != now.mode || (change.doNotDisturb ?? now.doNotDisturb) != now.doNotDisturb {
            soundProblems[device] = "The phone didn't allow that change."
        }
    }

    // MARK: Links and text

    /// Returns true once the phone has it.
    func send(_ text: String, to device: Fingerprint) async -> Bool {
        guard let server else { return false }
        return await withCheckedContinuation { done in server.share(device, text: text) { done.resume(returning: $0) } }
    }

    func open(_ item: ReceivedText) {
        if let link = item.link { NSWorkspace.shared.open(link) }
        dismiss(item)
    }

    func copy(_ item: ReceivedText) {
        clipboard.write(item.text)
        dismiss(item)
    }

    func dismiss(_ item: ReceivedText) {
        received.removeAll { $0.id == item.id }
        notifications?.withdraw(item)
    }
}

/// Keeps the clipboard in step with the connected phones.
@MainActor
final class ClipboardSync: ObservableObject {
    static let pausedKey = "clipboardPaused"

    @Published var paused = UserDefaults.standard.bool(forKey: pausedKey) {
        didSet { UserDefaults.standard.set(paused, forKey: Self.pausedKey); apply() }
    }
    /// macOS would interrupt with a question on every copy, or refuses outright.
    @Published private(set) var needsPermission = false
    var hasPhone = false { didSet { if hasPhone != oldValue { apply() } } }
    var server: HostServer? {
        didSet { gate = server.map { ClipboardGate(origin: $0.fingerprint) }; server?.setClipboardPaused(paused) }
    }
    /// Nobody copies anything while the displays are off.
    private var displaysAsleep = false { didSet { if displaysAsleep != oldValue { keepTime() } } }

    init() {
        let center = NSWorkspace.shared.notificationCenter
        for (name, asleep) in [(NSWorkspace.screensDidSleepNotification, true), (NSWorkspace.screensDidWakeNotification, false)] {
            center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in MainActor.assumeIsolated { self?.displaysAsleep = asleep } }
        }
    }

    private let pasteboard = ClipboardSync.board
    private var gate: ClipboardGate?
    private var timer: Timer?
    private var seen = 0
    private var reading = false

    /// Marks set by password managers and by tools that use the clipboard only for a moment, from nspasteboard.org.
    /// Text from Universal Clipboard is left out too, because reading it can wait on another device.
    private static let skip: Set<String> = [
        "org.nspasteboard.ConcealedType", "org.nspasteboard.TransientType", "org.nspasteboard.AutoGeneratedType",
        "com.agilebits.onepassword", "de.petermaurer.TransientPasteboardType", "com.typeit4me.clipping",
        "Pasteboard generator type", "com.apple.is-remote-clipboard", NSPasteboard.PasteboardType.fileURL.rawValue,
    ]

    private nonisolated static var board: NSPasteboard {
        #if DEBUG
        // Lets a development build be tested without touching the real clipboard.
        if let name = ProcessInfo.processInfo.environment["NEARLANE_PASTEBOARD"] { return NSPasteboard(name: .init(name)) }
        #endif
        return .general
    }

    private func apply() {
        server?.setClipboardPaused(paused)
        // What was copied before this moment stays here.
        seen = pasteboard.changeCount
        if hasPhone, !paused { refreshPermission() }
        keepTime()
    }

    private func keepTime() {
        timer?.invalidate()
        timer = nil
        guard hasPhone, !paused, !displaysAsleep else { return }
        // macOS has no notification for clipboard changes. Reading the counter is cheap.
        let timer = Timer(timeInterval: 0.5, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.check() } }
        timer.tolerance = 0.2
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    private func refreshPermission() {
        if #available(macOS 15.4, *) {
            let blocked = pasteboard.accessBehavior == .ask || pasteboard.accessBehavior == .alwaysDeny
            if blocked != needsPermission { needsPermission = blocked }
        }
    }

    private func check() {
        guard !reading, pasteboard.changeCount != seen else { return }
        seen = pasteboard.changeCount
        refreshPermission()
        let types = Set(pasteboard.types?.map(\.rawValue) ?? [])
        guard !needsPermission, types.isDisjoint(with: Self.skip), types.contains(NSPasteboard.PasteboardType.string.rawValue) else { return }
        // The first read can wait on a question from macOS, so keep it off the main thread.
        reading = true
        let expected = seen
        Task.detached {
            let text = Self.board.string(forType: .string)
            await self.finish(text, expected)
        }
    }

    /// Sends what is on the clipboard now, because someone asked, even while syncing is paused. Returns what to tell them.
    func sendNow(to device: Fingerprint) async -> (sent: Bool, message: String) {
        guard let server else { return (false, "Your phone isn't connected.") }
        // Separate from the usual gate, so the same text can be sent twice.
        let once = ClipboardGate(origin: server.fingerprint)
        let types = Set(pasteboard.types?.map(\.rawValue) ?? [])
        let marks = types.intersection(Self.skip)
        if marks.contains(NSPasteboard.PasteboardType.fileURL.rawValue) { return (false, "That's a file. Use Send File instead.") }
        if marks.contains("com.apple.is-remote-clipboard") { return (false, "That was copied on another Apple device. Copy it on this Mac first.") }
        guard marks.isEmpty else { return (false, "The app it came from marked it as private.") }
        guard types.contains(NSPasteboard.PasteboardType.string.rawValue) else { return (false, "There's no text on the clipboard.") }
        let text = await Task.detached { Self.board.string(forType: .string) }.value
        refreshPermission()
        guard let text, !text.isEmpty else { return (false, needsPermission ? "macOS isn't letting Nearlane read the clipboard." : "There's no text on the clipboard.") }
        guard var push = once.outgoing(text) else { return (false, "That's too long to send.") }
        // The phone may have copied something else since it last had this.
        push.asked = true
        let answer = await withCheckedContinuation { done in server.sendClipboard(device, push) { done.resume(returning: $0) } }
        return switch answer {
        case "done": delivered(push)
        case "paused": (false, "Clipboard sync is paused on the phone.")
        default: (false, "The phone didn't answer.")
        }
    }

    private func finish(_ text: String?, _ expected: Int) {
        reading = false
        refreshPermission()
        // Something newer was copied meanwhile, perhaps a password. The next check looks at it afresh.
        guard let text, !paused, pasteboard.changeCount == expected, let push = gate?.outgoing(text) else { return }
        server?.pushClipboard(push) { [weak self] arrived in
            // Until it has arrived, copying the same text again sends it again.
            if arrived { Task { @MainActor in self?.gate?.delivered(push) } }
        }
    }

    private func delivered(_ push: ClipboardPush) -> (sent: Bool, message: String) {
        gate?.delivered(push)
        return (true, "Ready to paste on your phone.")
    }

    func receive(_ push: ClipboardPush) {
        guard !paused, let text = gate?.incoming(push) else { return }
        put(text)
    }

    /// Text the phone already has.
    func write(_ text: String) {
        gate?.note(text)
        put(text)
    }

    private func put(_ text: String) {
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
        seen = pasteboard.changeCount
    }

    static func openSystemSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.settings.PrivacySecurity.extension?Privacy_Pasteboard") {
            NSWorkspace.shared.open(url)
        }
    }
}
