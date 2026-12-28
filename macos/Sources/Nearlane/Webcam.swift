import AppKit
import AVFoundation
import NearlaneCamera
import NearlaneCore
import SwiftUI
import SystemExtensions

/// The phone's camera as a webcam for other apps. macOS runs it as a system extension, which the user turns on once.
@MainActor
final class Webcam: NSObject, ObservableObject {
    enum Status: Equatable { case off, working, needsApproval, needsRestart, on }

    @Published private(set) var status = Status.off
    @Published private(set) var problem: String?

    let output = WebcamOutput(app: Webcam.app)
    private nonisolated static let app = Bundle.main.bundleIdentifier ?? "app.nearlane.mac"
    private nonisolated static let id = PhoneWebcam.extensionID(app: app)
    private static let bundle = Bundle(url: Bundle.main.bundleURL.appending(path: "Contents/Library/SystemExtensions/\(id).systemextension"))
    /// Only builds signed with an Apple Developer account carry the extension. See scripts/build-mac.sh.
    static var isIncluded: Bool { bundle != nil }
    private static var version: String? { bundle?.infoDictionary?["CFBundleVersion"] as? String }

    private var removing = false

    /// Asks macOS how things stand. It can be changed in System Settings at any time.
    func refresh() {
        guard Self.isIncluded, status != .working else { return }
        submit(.propertiesRequest(forExtensionWithIdentifier: Self.id, queue: .main))
    }

    func turnOn() {
        problem = nil
        status = .working
        // Feeding a camera counts as using one, so macOS asks about this too.
        AVCaptureDevice.requestAccess(for: .video) { allowed in
            Task { @MainActor in
                guard allowed else {
                    self.status = .off
                    self.problem = "Allow Nearlane in System Settings, Privacy & Security, Camera. It passes on your phone's camera and never uses this Mac's own."
                    return
                }
                self.activate()
            }
        }
    }

    func turnOff() {
        problem = nil
        status = .working
        removing = true
        output.setOn(false)
        submit(.deactivationRequest(forExtensionWithIdentifier: Self.id, queue: .main))
    }

    static func openSystemSettings() {
        NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.LoginItems-Settings.extension")!)
    }

    private func activate() {
        removing = false
        submit(.activationRequest(forExtensionWithIdentifier: Self.id, queue: .main))
    }

    private func submit(_ request: OSSystemExtensionRequest) {
        request.delegate = self
        OSSystemExtensionManager.shared.submitRequest(request)
    }

    private func found(_ versions: [(version: String, enabled: Bool, waiting: Bool)]) {
        if versions.contains(where: \.waiting) { status = .needsApproval; return }
        guard let current = versions.first(where: \.enabled) else { status = .off; return }
        status = .on
        // Nearlane was updated, so update the camera too.
        if current.version != Self.version { activate() }
    }

    private func finished(_ result: OSSystemExtensionRequest.Result) {
        if result == .willCompleteAfterReboot { status = .needsRestart } else { status = removing ? .off : .on }
        removing = false
    }

    private func failed(_ error: Error) {
        removing = false
        status = .off
        problem = switch (error as? OSSystemExtensionError)?.code {
        case .unsupportedParentBundleLocation: "Move Nearlane to your Applications folder, open it from there, and try again."
        case .requestCanceled, .requestSuperseded, .authorizationRequired: nil
        case .forbiddenBySystemPolicy: "This Mac's settings don't allow it. If someone else manages this Mac, ask them."
        case .missingEntitlement, .codeSignatureInvalid, .validationFailed: "This copy of Nearlane isn't signed for it. Install it again."
        default: "macOS couldn't change it. \(error.localizedDescription)"
        }
    }
}

extension Webcam: OSSystemExtensionRequestDelegate {
    nonisolated func request(_: OSSystemExtensionRequest, actionForReplacingExtension _: OSSystemExtensionProperties,
                             withExtension _: OSSystemExtensionProperties) -> OSSystemExtensionRequest.ReplacementAction { .replace }
    nonisolated func requestNeedsUserApproval(_: OSSystemExtensionRequest) { Task { @MainActor in status = .needsApproval } }
    nonisolated func request(_: OSSystemExtensionRequest, didFinishWithResult result: OSSystemExtensionRequest.Result) { Task { @MainActor in finished(result) } }
    nonisolated func request(_: OSSystemExtensionRequest, didFailWithError error: Error) { Task { @MainActor in failed(error) } }
    nonisolated func request(_: OSSystemExtensionRequest, foundProperties properties: [OSSystemExtensionProperties]) {
        let versions = properties.filter { !$0.isUninstalling }.map { (version: $0.bundleVersion, enabled: $0.isEnabled, waiting: $0.isAwaitingUserApproval) }
        Task { @MainActor in found(versions) }
    }
}

/// Passes the phone's camera on to the extension, away from the main thread.
final class WebcamOutput: @unchecked Sendable {
    /// It can't go on without a new keyframe. Called on a private queue.
    var onLost: (@Sendable () -> Void)?
    private let queue = DispatchQueue(label: "app.nearlane.webcam", qos: .userInteractive)
    private let feed: PhoneWebcamFeed
    private let composer = PictureComposer()
    private var reader = H264Reader()
    private var isOn = false
    private var tried = Date.distantPast
    private var asked = Date.distantPast
    private let gate = FrameGate()

    init(app: String) { feed = PhoneWebcamFeed(app: app) }

    /// On only while the phone's camera is showing, so its screen can never reach a call.
    func setOn(_ on: Bool) {
        queue.async { [self] in
            guard isOn != on else { return }
            isOn = on
            tried = .distantPast
            if !on { feed.stop(); reader.reset(); composer.reset() }
        }
    }

    func show(_ frame: VideoFrame) {
        guard gate.enter(keyframe: frame.keyframe) else { return queue.async { if self.isOn { self.askForKeyframe() } } }
        queue.async { [self] in
            defer { gate.leave() }
            guard isOn, connect() else { return }
            if let sample = reader.sample(frame), let picture = composer.compose(sample, turns: frame.turns) { return feed.send(picture) }
            reader.reset()
            askForKeyframe()
        }
    }

    private func askForKeyframe() {
        if Date().timeIntervalSince(asked) > 1 { asked = Date(); onLost?() }
    }

    /// The camera can be turned on in the middle, so keep looking, but not for every picture.
    private func connect() -> Bool {
        if feed.isOpen { return true }
        guard Date().timeIntervalSince(tried) > 2 else { return false }
        tried = Date()
        return feed.start()
    }
}

/// The settings for it. Only shown when this copy of Nearlane can do it.
struct WebcamSettings: View {
    @EnvironmentObject private var webcam: Webcam

    var body: some View {
        Section("Phone as a webcam") {
            LabeledContent {
                switch webcam.status {
                case .off: Button("Turn On") { webcam.turnOn() }
                case .working: ProgressView().controlSize(.small)
                case .needsApproval: Button("Open System Settings") { Webcam.openSystemSettings() }
                case .needsRestart: EmptyView()
                case .on: Button("Turn Off") { webcam.turnOff() }
                }
            } label: {
                Text("Use the phone's camera in other apps")
                switch webcam.status {
                case .off, .working: Text("Adds “\(PhoneWebcam.name)” to the cameras in Zoom, FaceTime and other apps.")
                case .needsApproval: Text("Waiting for your approval. In Login Items & Extensions, open Camera Extensions and turn on Nearlane.")
                case .needsRestart: Text("Restart this Mac to finish.")
                case .on: Text("Choose Use Phone Camera in Nearlane, then pick “\(PhoneWebcam.name)” in the other app. Your phone's screen is never sent there.")
                }
            }
            if let problem = webcam.problem { Label(problem, systemImage: "exclamationmark.triangle").foregroundStyle(Theme.orange) }
        }
        .onAppear { webcam.refresh() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in webcam.refresh() }
    }
}
