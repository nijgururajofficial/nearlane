import AppKit
import AVFoundation
import NearlaneCore
import SwiftUI

/// The phone's camera or screen on this Mac. One at a time.
@MainActor
final class PhoneVideo: ObservableObject {
    enum Phase: Equatable {
        case off
        /// Until the phone answers at all.
        case asking
        /// Until someone taps the phone.
        case waiting
        case live
        case ended(String)
    }

    @Published private(set) var phase = Phase.off { didSet { updateWebcam(); updateControl() } }
    @Published private(set) var source = VideoSource.camera { didSet { updateWebcam(); updateControl() } }
    @Published private(set) var facing = CameraFacing.back
    @Published private(set) var device: Fingerprint?
    /// Upright size of the picture, once there is one.
    @Published private(set) var size: CGSize?

    /// Whether the phone lets this Mac tap and type on its screen. Nil when it can't say, because its Nearlane is older.
    @Published private(set) var control: Bool? { didSet { updateControl() } }
    /// Set for a moment after a click that the phone doesn't allow.
    @Published private(set) var refused = false

    let screen = VideoScreen()
    let phone = PhoneOperator()
    /// Where the camera also goes, for other apps to use.
    let webcam: WebcamOutput
    var openWindow: (() -> Void)?
    var server: HostServer? {
        didSet {
            let screen = screen, webcam = webcam
            server?.onVideoFrame = { _, frame in screen.show(frame); webcam.show(frame) }
        }
    }
    /// Answers to an earlier request must not change what a later one shows.
    private var attempt = 0

    init(webcam: WebcamOutput) {
        self.webcam = webcam
        webcam.onLost = { [weak self] in Task { @MainActor in self?.recover() } }
        screen.onSize = { [weak self] size in Task { @MainActor in self?.size = size } }
        phone.touch = { [weak self] touch in self?.operate { $0.touch($1, touch) } }
        phone.type = { [weak self] text in self?.operate { $0.type($1, text) } }
        phone.press = { [weak self] key in self?.operate { $0.press($1, key) } }
        phone.onRefused = { [weak self] in self?.showRefused() }
        screen.onLost = { [weak self] in Task { @MainActor in self?.recover() } }
    }

    /// The phone can be operated right now.
    var isOperable: Bool { phase == .live && source == .screen && control == true }

    var isActive: Bool { phase == .asking || phase == .waiting || phase == .live }

    /// Asks the phone and opens the window.
    func start(_ source: VideoSource, on device: Fingerprint, facing: CameraFacing? = nil) {
        if isActive, let old = self.device, old != device { server?.stopVideo(old) }
        let turning = phase == .live && self.source == source && self.device == device
        // First, so pictures of the screen that are still arriving never count as the camera.
        if !turning { phase = .asking; clear() }
        self.source = source
        self.device = device
        self.facing = facing ?? self.facing
        openWindow?()
        attempt += 1
        let mine = attempt
        server?.startVideo(device, source, facing: source == .camera ? self.facing : nil) { [weak self] answer in
            Task { @MainActor in
                guard let self, self.attempt == mine else { return }
                switch answer {
                case .state(let state): self.apply(state)
                case .unsupported: self.end("Update Nearlane on the phone to use this.")
                case .noAnswer: self.end("The phone didn't answer.")
                }
            }
        }
    }

    func switchCamera() {
        guard let device, source == .camera else { return }
        start(.camera, on: device, facing: facing == .back ? .front : .back)
    }

    func stop() {
        attempt += 1
        if isActive, let device { server?.stopVideo(device) }
        phase = .off
        clear()
    }

    func handle(_ device: Fingerprint, _ state: VideoState) {
        guard device == self.device, state.source == source, isActive else { return }
        apply(state)
    }

    func connectedDevicesChanged(_ connected: Set<Fingerprint>) {
        if isActive, let device, !connected.contains(device) { end("The phone disconnected.") }
    }

    private func apply(_ state: VideoState) {
        if let facing = state.facing { self.facing = facing }
        switch state.state {
        case .waiting: phase = .waiting
        case .live:
            control = state.control
            phase = .live
        case .ended: end(Self.explain(state))
        }
    }

    private func end(_ why: String) {
        attempt += 1
        phase = .ended(why)
        clear()
    }

    private func clear() {
        size = nil
        screen.clear()
    }

    private func operate(_ send: (HostServer, Fingerprint) -> Void) { if isOperable, let server, let device { send(server, device) } }
    private func updateControl() {
        phone.isAllowed = isOperable
        if isOperable || phase != .live { refused = false }
    }

    private func showRefused() {
        guard phase == .live, source == .screen, !refused else { return }
        refused = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) { [weak self] in self?.refused = false }
    }

    private func updateWebcam() { webcam.setOn(phase == .live && source == .camera) }

    private func recover() {
        if phase == .live, let device { server?.requestKeyframe(device) }
    }

    private static func explain(_ state: VideoState) -> String {
        switch state.reason {
        case "declined": "It was declined on the phone."
        case "no_permission": "Nearlane may not use the camera on the phone. Allow it in the phone's settings for Nearlane."
        case "no_answer": "Nobody answered on the phone."
        case "stopped": state.source == .screen ? "It was stopped on the phone. Android also stops it when the phone locks." : "It was stopped on the phone."
        default: state.source == .camera ? "The phone couldn't start its camera. Another app may be using it." : "The phone couldn't share its screen."
        }
    }
}

/// Decodes and draws, away from the main thread.
final class VideoScreen: @unchecked Sendable {
    let layer = AVSampleBufferDisplayLayer()
    /// Upright size, whenever it changes. Called on a private queue.
    var onSize: (@Sendable (CGSize) -> Void)?
    /// It can't go on without a new keyframe. Called on a private queue.
    var onLost: (@Sendable () -> Void)?
    /// Called on the main thread when the picture has to be laid out again.
    var onLayout: (@MainActor () -> Void)?

    private let queue = DispatchQueue(label: "app.nearlane.video", qos: .userInteractive)
    private var reader = H264Reader()
    private var shown: (size: CGSize, turns: Int)?
    private var asked = Date.distantPast
    private let gate = FrameGate()
    /// Size as compressed and quarter turns, for the layout. Main thread only.
    @MainActor private(set) var picture: (size: CGSize, turns: Int)?

    init() { layer.videoGravity = .resize }

    func show(_ frame: VideoFrame) {
        guard gate.enter(keyframe: frame.keyframe) else { return queue.async { self.askForKeyframe() } }
        queue.async { [self] in
            defer { gate.leave() }
            let renderer = layer.sampleBufferRenderer
            if renderer.status == .failed || renderer.requiresFlushToResumeDecoding {
                renderer.flush()
                if !frame.keyframe { reader.reset() }
            }
            guard let sample = reader.sample(frame), let size = reader.size else {
                return askForKeyframe()
            }
            renderer.enqueue(sample)
            guard shown?.size != size || shown?.turns != frame.turns else { return }
            let turns = frame.turns
            shown = (size, turns)
            onSize?(turns % 2 == 0 ? size : CGSize(width: size.height, height: size.width))
            DispatchQueue.main.async { MainActor.assumeIsolated { self.picture = (size, turns); self.onLayout?() } }
        }
    }

    /// The phone needs a moment to answer, so don't ask for every picture.
    private func askForKeyframe() {
        if Date().timeIntervalSince(asked) > 1 { asked = Date(); onLost?() }
    }

    func clear() {
        queue.async { [self] in
            reader.reset()
            shown = nil
            layer.sampleBufferRenderer.flush(removingDisplayedImage: true, completionHandler: nil)
        }
    }
}

/// Fits the picture into the window and turns it upright.
struct VideoPicture: NSViewRepresentable {
    let screen: VideoScreen
    /// For the phone's screen, not its camera.
    var phone: PhoneOperator?
    /// Takes the keyboard as soon as it may be used.
    var takesKeys = false

    func makeNSView(context _: Context) -> PictureView { PictureView(screen) }
    func updateNSView(_ view: PictureView, context _: Context) {
        view.phone = phone
        if takesKeys, view.window?.firstResponder !== view { DispatchQueue.main.async { view.window?.makeFirstResponder(view) } }
    }

    final class PictureView: OperableView {
        private let screen: VideoScreen
        override var pictureFrame: CGRect { screen.layer.frame }

        init(_ screen: VideoScreen) {
            self.screen = screen
            super.init(frame: .zero)
            wantsLayer = true
            layer?.masksToBounds = true
            layer?.addSublayer(screen.layer)
            screen.onLayout = { [weak self] in self?.needsLayout = true }
        }
        @available(*, unavailable) required init?(coder _: NSCoder) { nil }

        override func layout() {
            super.layout()
            guard let picture = screen.picture, picture.size.width > 0, picture.size.height > 0 else { return }
            let sideways = picture.turns % 2 != 0
            let upright = sideways ? CGSize(width: picture.size.height, height: picture.size.width) : picture.size
            let scale = min(bounds.width / upright.width, bounds.height / upright.height)
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            screen.layer.setAffineTransform(.identity)
            screen.layer.bounds = CGRect(x: 0, y: 0, width: picture.size.width * scale, height: picture.size.height * scale)
            screen.layer.position = CGPoint(x: bounds.midX, y: bounds.midY)
            // Layers here have their origin at the bottom left, so clockwise is negative.
            screen.layer.setAffineTransform(CGAffineTransform(rotationAngle: -CGFloat(picture.turns) * .pi / 2))
            CATransaction.commit()
        }
    }
}
