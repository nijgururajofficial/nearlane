import CoreMedia
import CoreMediaIO
import Foundation

/// Sends pictures from the app to its camera extension. Use it from one queue only.
public final class PhoneWebcamFeed {
    private let deviceID: UUID
    private var open: (device: CMIODeviceID, stream: CMIOStreamID, queue: CMSimpleQueue)?

    public init(app: String) { deviceID = PhoneWebcam.deviceID(app: app) }
    deinit { stop() }

    public var isOpen: Bool { open != nil }

    /// Returns false while the extension isn't installed or not turned on.
    public func start() -> Bool {
        if open != nil { return true }
        guard let device = Self.devices().first(where: { Self.text($0, kCMIODevicePropertyDeviceUID) == deviceID.uuidString }) else { return false }
        // The camera is first and its input second. See `CameraProvider`.
        let streams = Self.ids(device, kCMIODevicePropertyStreams)
        guard streams.count == 2 else { return false }
        var queue: Unmanaged<CMSimpleQueue>?
        guard CMIOStreamCopyBufferQueue(streams[1], { _, _, _ in }, nil, &queue) == noErr, let queue = queue?.takeRetainedValue() else { return false }
        guard CMIODeviceStartStream(device, streams[1]) == noErr else { return false }
        open = (device, streams[1], queue)
        return true
    }

    public func stop() {
        if let open { CMIODeviceStopStream(open.device, open.stream) }
        open = nil
    }

    public func send(_ picture: CVPixelBuffer) {
        // A full queue means the extension is behind. Skipping keeps the picture current.
        guard let open, CMSimpleQueueGetCount(open.queue) < CMSimpleQueueGetCapacity(open.queue), let sample = PhoneWebcam.sample(picture) else { return }
        let kept = Unmanaged.passRetained(sample)
        if CMSimpleQueueEnqueue(open.queue, element: kept.toOpaque()) != noErr { kept.release() }
    }

    // MARK: Looking things up in CoreMediaIO

    private static func address(_ selector: Int) -> CMIOObjectPropertyAddress {
        CMIOObjectPropertyAddress(mSelector: CMIOObjectPropertySelector(selector), mScope: CMIOObjectPropertyScope(kCMIOObjectPropertyScopeGlobal),
                                  mElement: CMIOObjectPropertyElement(kCMIOObjectPropertyElementMain))
    }

    static func devices() -> [CMIODeviceID] { ids(CMIOObjectID(kCMIOObjectSystemObject), kCMIOHardwarePropertyDevices) }

    private static func ids(_ object: CMIOObjectID, _ selector: Int) -> [CMIOObjectID] {
        var address = address(selector), size: UInt32 = 0, used: UInt32 = 0
        guard CMIOObjectGetPropertyDataSize(object, &address, 0, nil, &size) == noErr, size > 0 else { return [] }
        var found = [CMIOObjectID](repeating: 0, count: Int(size) / MemoryLayout<CMIOObjectID>.size)
        guard CMIOObjectGetPropertyData(object, &address, 0, nil, size, &used, &found) == noErr else { return [] }
        return Array(found.prefix(Int(used) / MemoryLayout<CMIOObjectID>.size))
    }

    private static func text(_ object: CMIOObjectID, _ selector: Int) -> String? {
        var address = address(selector), used: UInt32 = 0
        var value: Unmanaged<CFString>?
        guard CMIOObjectGetPropertyData(object, &address, 0, nil, UInt32(MemoryLayout<CFString?>.size), &used, &value) == noErr else { return nil }
        return value?.takeRetainedValue() as String?
    }
}
