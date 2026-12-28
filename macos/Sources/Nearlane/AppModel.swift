import AppKit
import NearlaneCore
import SwiftUI

@MainActor
final class AppModel: ObservableObject {
    enum EchoResult: Equatable { case running, ok(milliseconds: Int), noAnswer }

    @Published private(set) var snapshot = HostSnapshot()
    @Published private(set) var echo: [Fingerprint: EchoResult] = [:]
    /// Set when the Keychain could not be read. Nothing works without the identity key.
    @Published private(set) var startupError: String?
    @Published var tab = MainTab.today
    let log: EventLog
    let login = LoginItem()
    let shortcuts = Shortcuts()
    let notifications = PhoneNotifications()
    let tools = PhoneTools()
    let files = PhoneFiles()
    let webcam = Webcam()
    let video: PhoneVideo
    private var server: HostServer?
    private var activity: NSObjectProtocol?

    let macName = Host.current().localizedName ?? "Mac"

    init() {
        log = EventLog(file: Self.logFile)
        video = PhoneVideo(webcam: webcam.output)
        log.add("app_started")
        start()
        let workspace = NSWorkspace.shared.notificationCenter
        // Posted on the main thread. macOS waits for these before it sleeps.
        workspace.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: nil) { [weak self] _ in
            MainActor.assumeIsolated { self?.server?.sleep() }
        }
        workspace.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: nil) { [weak self] _ in
            MainActor.assumeIsolated { self?.server?.wake() }
        }
        NotificationCenter.default.addObserver(forName: NSApplication.willTerminateNotification, object: nil, queue: nil) { [weak self] _ in
            MainActor.assumeIsolated { self?.server?.quit() }
        }
        shortcuts.run = { [weak self] in self?.perform($0) }
        webcam.refresh()
    }

    private static var logFile: URL {
        #if DEBUG
        if let path = ProcessInfo.processInfo.environment["NEARLANE_STATE_DIR"] { return URL(filePath: path).appending(path: "events.log") }
        #endif
        let name = Bundle.main.infoDictionary?["CFBundleName"] as? String ?? "Nearlane"
        return URL.libraryDirectory.appending(path: "Logs/\(name)/events.log")
    }

    func start() {
        guard server == nil else { return }
        startupError = nil
        do {
            let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "dev"
            let server = HostServer(store: try TrustStore(storage: Self.storage()), name: macName, appVersion: version, log: log)
            server.onChange = { [weak self] snapshot in
                DispatchQueue.main.async { self?.apply(snapshot) }
            }
            server.onNotification = { [weak self] event in
                DispatchQueue.main.async { self?.notifications.handle(event) }
            }
            self.server = server
            notifications.server = server
            server.onTool = { [weak self] event in
                DispatchQueue.main.async {
                    switch event {
                    case .photosChanged(let device): self?.files.photosChanged(device)
                    case .videoOffered(let device, let source): self?.video.start(source, on: device)
                    case .video(let device, let state): self?.video.handle(device, state)
                    default: self?.tools.handle(event)
                    }
                }
            }
            tools.server = server
            tools.notifications = notifications
            notifications.tools = tools
            notifications.files = files
            files.debugLog = log
            files.server = server
            video.server = server
            files.notifications = notifications
            server.start()
        } catch {
            startupError = error.localizedDescription
        }
    }

    private static func storage() throws -> SecretStorage {
        #if DEBUG
        // Lets a development build run beside a real install without touching the Keychain.
        if let path = ProcessInfo.processInfo.environment["NEARLANE_STATE_DIR"] {
            return try FileStorage(directory: URL(filePath: path))
        }
        #endif
        // The dev build has its own bundle ID, so it gets its own key and pairings.
        return KeychainStorage(service: Bundle.main.bundleIdentifier ?? "app.nearlane.mac")
    }

    private func apply(_ new: HostSnapshot) {
        for gone in Set(snapshot.devices.map(\.id)).subtracting(new.devices.map(\.id)) {
            notifications.forget(gone)
            tools.forget(gone)
            files.forget(gone)
        }
        snapshot = new
        if !new.devices.isEmpty { notifications.requestPermissionIfNeeded() }
        let connected = Set(new.devices.filter { $0.connectedSince != nil }.map(\.id))
        tools.connectedDevicesChanged(connected)
        files.connectedDevicesChanged(connected)
        video.connectedDevicesChanged(connected)
        echo = echo.filter { connected.contains($0.key) }
        // Without this, macOS slows down the timers of an app with no windows. The Mac may still go to sleep.
        if !connected.isEmpty {
            if activity == nil {
                activity = ProcessInfo.processInfo.beginActivity(options: .userInitiatedAllowingIdleSystemSleep, reason: "Connected to a phone")
            }
        } else if let running = activity {
            ProcessInfo.processInfo.endActivity(running)
            activity = nil
        }
    }

    var fingerprint: Fingerprint? { server?.fingerprint }
    func isConnected(_ fp: Fingerprint) -> Bool { snapshot.devices.contains { $0.id == fp && $0.connectedSince != nil } }
    var connectedCount: Int { snapshot.devices.filter { $0.connectedSince != nil }.count }

    var statusLine: String {
        if startupError != nil { return "Nearlane can't start" }
        switch snapshot.listening {
        case .failed: return "Not reachable on the network"
        case .notAllowed: return "Local network access is off"
        default: break
        }
        if !snapshot.online { return "This Mac isn't on a network" }
        if snapshot.devices.isEmpty { return "No phone paired" }
        let names = snapshot.devices.filter { $0.connectedSince != nil }.map(\.trusted.name)
        if names.isEmpty, let old = snapshot.devices.compactMap(\.outdated).first {
            return old == .mac ? "Update Nearlane on this Mac" : "Update Nearlane on your phone"
        }
        return names.isEmpty ? "Waiting for your phone" : "Connected to \(names.formatted())"
    }

    // MARK: Quick actions

    /// The phone that shortcuts and menu items act on.
    var target: HostSnapshot.Device? { snapshot.devices.first(where: \.connected) }

    /// `quietly` is for actions whose result already shows on screen.
    func perform(_ action: QuickAction) {
        guard let phone = target else {
            return notifications.tell("\(action.title) didn't work", snapshot.devices.isEmpty ? "Pair a phone first." : "Your phone isn't connected.", brief: false)
        }
        switch action {
        case .clipboard:
            Task {
                let result = await tools.clipboard.sendNow(to: phone.id)
                notifications.tell(result.sent ? "Clipboard sent" : "Clipboard not sent", result.message, brief: result.sent)
            }
        case .file:
            chooseFiles(for: phone)
        case .ring:
            let ringing = tools.rings[phone.id] == .ringing
            tools.ring(phone.id, !ringing)
            notifications.tell(ringing ? "Ringing stopped" : "Ringing \(phone.trusted.name)", ringing ? "" : "Use the shortcut again to stop.", brief: true)
        }
    }

    /// Shows the camera or the screen of the phone that menu items act on.
    func show(_ source: VideoSource) { if let phone = target { video.start(source, on: phone.id) } }

    func chooseFiles(for phone: HostSnapshot.Device) {
        NSApp.activate()
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.prompt = "Send"
        panel.message = "Choose files to send to \(phone.trusted.name)."
        panel.begin { [weak self] answer in
            MainActor.assumeIsolated { if answer == .OK { self?.files.send(panel.urls, to: phone.id) } }
        }
    }

    /// Every Pair button calls this, and nothing else shows a QR code. Always makes a new code, whatever old result
    /// is showing, but leaves codes already being compared alone.
    func startPairing() {
        if case .verifying = snapshot.pairing { return }
        server?.beginPairing()
    }
    func cancelPairing() { server?.cancelPairing() }
    func confirmPairing() { server?.confirmPairing() }
    func unpair(_ fp: Fingerprint) { server?.unpair(fp) }

    func testConnection(_ fp: Fingerprint) {
        echo[fp] = .running
        server?.echo(fp) { [weak self] seconds in
            Task { @MainActor in
                self?.echo[fp] = seconds.map { .ok(milliseconds: max(1, Int($0 * 1000))) } ?? .noAnswer
            }
        }
    }
}
