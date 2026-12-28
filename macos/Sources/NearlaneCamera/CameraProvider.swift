import AppKit
import CoreMediaIO

/// The virtual camera. Runs in the extension's own process, started by macOS when an app wants the camera.
/// The app sends finished pictures into `sink`, and other apps receive them from `camera`.
public final class CameraProvider: NSObject, CMIOExtensionProviderSource, CMIOExtensionDeviceSource {
    public private(set) var provider: CMIOExtensionProvider!
    private(set) var device: CMIOExtensionDevice!
    private var camera: CMIOExtensionStream!
    private var sink: CMIOExtensionStream!
    private let queue = DispatchQueue(label: "app.nearlane.camera", qos: .userInteractive)
    // All of these are used on `queue` only.
    private var watchers = 0
    private var feeding: CMIOExtensionClient?
    private var lastPicture = DispatchTime(uptimeNanoseconds: 0)
    private var timer: DispatchSourceTimer?
    private lazy var idlePicture = Self.drawIdlePicture()

    /// `app` is the bundle ID of the app this extension belongs to.
    public init(app: String) throws {
        super.init()
        provider = CMIOExtensionProvider(source: self, clientQueue: nil)
        device = CMIOExtensionDevice(localizedName: PhoneWebcam.name + (app.hasSuffix(".dev") ? " (Dev)" : ""), deviceID: PhoneWebcam.deviceID(app: app), legacyDeviceID: nil, source: self)
        var description: CMFormatDescription?
        CMVideoFormatDescriptionCreate(allocator: nil, codecType: kCVPixelFormatType_32BGRA, width: PhoneWebcam.size.width, height: PhoneWebcam.size.height,
                                       extensions: nil, formatDescriptionOut: &description)
        guard let description else { throw CocoaError(.featureUnsupported) }
        let format = CMIOExtensionStreamFormat(formatDescription: description, maxFrameDuration: PhoneWebcam.frameDuration,
                                               minFrameDuration: PhoneWebcam.frameDuration, validFrameDurations: nil)
        let cameraSource = StreamSource(format) { [unowned self] _ in setWatching(true) } onStop: { [unowned self] in setWatching(false) }
        // Only Nearlane may put pictures in.
        let sinkSource = StreamSource(format, allowed: { $0.signingID == app }) { [unowned self] in feed(from: $0) } onStop: { [unowned self] in feed(from: nil) }
        sources = [cameraSource, sinkSource]
        camera = CMIOExtensionStream(localizedName: PhoneWebcam.name, streamID: UUID(), direction: .source, clockType: .hostTime, source: cameraSource)
        sink = CMIOExtensionStream(localizedName: PhoneWebcam.name + " input", streamID: UUID(), direction: .sink, clockType: .hostTime, source: sinkSource)
        // `PhoneWebcamFeed` relies on this order.
        try device.addStream(camera)
        try device.addStream(sink)
        try provider.addDevice(device)
    }

    /// The streams hold their sources weakly.
    private var sources: [StreamSource] = []

    // MARK: Pictures

    private func setWatching(_ on: Bool) {
        queue.async { [self] in
            watchers = max(0, watchers + (on ? 1 : -1))
            if watchers == 0 { timer?.cancel(); timer = nil }
            guard watchers > 0, timer == nil else { return }
            let timer = DispatchSource.makeTimerSource(queue: queue)
            timer.schedule(deadline: .now(), repeating: .milliseconds(100))
            timer.setEventHandler { [unowned self] in sendIdlePicture() }
            timer.resume()
            self.timer = timer
        }
    }

    /// Apps show an error when a camera sends nothing, so say what to do instead.
    private func sendIdlePicture() {
        guard feeding == nil || DispatchTime.now().uptimeNanoseconds - lastPicture.uptimeNanoseconds > 1_000_000_000,
              let idlePicture, let sample = PhoneWebcam.sample(idlePicture) else { return }
        camera.send(sample, discontinuity: [], hostTimeInNanoseconds: DispatchTime.now().uptimeNanoseconds)
    }

    private func feed(from client: CMIOExtensionClient?) {
        queue.async { [self] in
            feeding = client
            if let client { takeNext(from: client) }
        }
    }

    private func takeNext(from client: CMIOExtensionClient) {
        sink.consumeSampleBuffer(from: client) { [weak self] sample, number, _, _, error in
            guard let self else { return }
            // After an error, wait a little rather than spin.
            queue.asyncAfter(deadline: .now() + (error == nil ? 0 : 0.1)) { self.took(sample, number, from: client) }
        }
    }

    private func took(_ sample: CMSampleBuffer?, _ number: UInt64, from client: CMIOExtensionClient) {
        guard feeding === client else { return }
        if let sample {
            lastPicture = .now()
            if watchers > 0 { camera.send(sample, discontinuity: [], hostTimeInNanoseconds: lastPicture.uptimeNanoseconds) }
            sink.notifyScheduledOutputChanged(CMIOExtensionScheduledOutput(sequenceNumber: number, hostTimeInNanoseconds: lastPicture.uptimeNanoseconds))
        }
        takeNext(from: client)
    }

    static func drawIdlePicture() -> CVPixelBuffer? {
        guard let pool = PhoneWebcam.makePool() else { return nil }
        var made: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &made)
        guard let made else { return nil }
        CVPixelBufferLockBaseAddress(made, [])
        defer { CVPixelBufferUnlockBaseAddress(made, []) }
        let width = CVPixelBufferGetWidth(made), height = CVPixelBufferGetHeight(made)
        guard let context = CGContext(data: CVPixelBufferGetBaseAddress(made), width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: CVPixelBufferGetBytesPerRow(made), space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue) else { return nil }
        context.setFillColor(CGColor(gray: 0.09, alpha: 1))
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        NSGraphicsContext.saveGraphicsState()
        defer { NSGraphicsContext.restoreGraphicsState() }
        NSGraphicsContext.current = NSGraphicsContext(cgContext: context, flipped: false)
        for (text, size, y) in [("Phone camera is off", 76.0, 560.0), ("In Nearlane, choose Use Phone Camera", 44.0, 460.0)] {
            let line = NSAttributedString(string: text, attributes: [.font: NSFont.systemFont(ofSize: size, weight: .semibold), .foregroundColor: NSColor.white])
            line.draw(at: NSPoint(x: (Double(width) - line.size().width) / 2, y: y))
        }
        return made
    }

    // MARK: Descriptions macOS asks for

    public func connect(to _: CMIOExtensionClient) throws {}
    public func disconnect(from _: CMIOExtensionClient) {}
    public var availableProperties: Set<CMIOExtensionProperty> { [.providerManufacturer, .deviceTransportType, .deviceModel] }

    public func providerProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionProviderProperties {
        let answer = CMIOExtensionProviderProperties(dictionary: [:])
        if properties.contains(.providerManufacturer) { answer.manufacturer = "Nearlane" }
        return answer
    }
    public func setProviderProperties(_: CMIOExtensionProviderProperties) throws {}

    public func deviceProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionDeviceProperties {
        let answer = CMIOExtensionDeviceProperties(dictionary: [:])
        if properties.contains(.deviceTransportType) { answer.transportType = 0x76697274 } // 'virt'
        if properties.contains(.deviceModel) { answer.model = PhoneWebcam.name }
        return answer
    }
    public func setDeviceProperties(_: CMIOExtensionDeviceProperties) throws {}
}

private final class StreamSource: NSObject, CMIOExtensionStreamSource {
    let formats: [CMIOExtensionStreamFormat]
    private let allowed: (CMIOExtensionClient) -> Bool
    private let onStart: (CMIOExtensionClient?) -> Void
    private let onStop: () -> Void
    private var client: CMIOExtensionClient?

    init(_ format: CMIOExtensionStreamFormat, allowed: @escaping (CMIOExtensionClient) -> Bool = { _ in true },
         onStart: @escaping (CMIOExtensionClient?) -> Void, onStop: @escaping () -> Void) {
        formats = [format]
        self.allowed = allowed
        self.onStart = onStart
        self.onStop = onStop
    }

    let availableProperties: Set<CMIOExtensionProperty> = [.streamActiveFormatIndex, .streamFrameDuration, .streamSinkBufferQueueSize, .streamSinkBuffersRequiredForStartup]

    func streamProperties(forProperties properties: Set<CMIOExtensionProperty>) throws -> CMIOExtensionStreamProperties {
        let answer = CMIOExtensionStreamProperties(dictionary: [:])
        if properties.contains(.streamActiveFormatIndex) { answer.activeFormatIndex = 0 }
        if properties.contains(.streamFrameDuration) { answer.frameDuration = PhoneWebcam.frameDuration }
        // Short, so pictures never pile up and arrive late.
        if properties.contains(.streamSinkBufferQueueSize) { answer.sinkBufferQueueSize = 2 }
        if properties.contains(.streamSinkBuffersRequiredForStartup) { answer.sinkBuffersRequiredForStartup = 1 }
        return answer
    }
    /// There is one format and one speed, so there is nothing to change.
    func setStreamProperties(_: CMIOExtensionStreamProperties) throws {}

    func authorizedToStartStream(for client: CMIOExtensionClient) -> Bool {
        guard allowed(client) else { return false }
        self.client = client
        return true
    }
    func startStream() throws { onStart(client) }
    func stopStream() throws { onStop() }
}
