import CoreMedia
import CoreVideo
import Foundation

/// What the app and its camera extension have to agree on.
public enum PhoneWebcam {
    public static let name = "Nearlane Phone Camera"
    public static let size = CMVideoDimensions(width: 1920, height: 1080)
    public static let frameDuration = CMTime(value: 1, timescale: 30)

    /// The extension's bundle ID starts with the app's, as macOS requires.
    public static func extensionID(app: String) -> String { app + ".camera" }
    /// The normal and the dev app each have their own camera, so both can be installed.
    public static func deviceID(app: String) -> UUID {
        UUID(uuidString: app.hasSuffix(".dev") ? "6B0D4C1E-3F0B-4B57-9E53-0B8C6E1F7A02" : "6B0D4C1E-3F0B-4B57-9E53-0B8C6E1F7A01")!
    }

    static func makePool() -> CVPixelBufferPool? {
        var pool: CVPixelBufferPool?
        CVPixelBufferPoolCreate(nil, nil, [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA, kCVPixelBufferWidthKey: size.width, kCVPixelBufferHeightKey: size.height,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary, kCVPixelBufferCGBitmapContextCompatibilityKey: true, kCVPixelBufferMetalCompatibilityKey: true,
        ] as CFDictionary, &pool)
        return pool
    }

    /// Wraps a finished picture, stamped with the current time.
    static func sample(_ picture: CVPixelBuffer) -> CMSampleBuffer? {
        var format: CMVideoFormatDescription?, sample: CMSampleBuffer?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: picture, formatDescriptionOut: &format)
        guard let format else { return nil }
        var timing = CMSampleTimingInfo(duration: frameDuration, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: picture, formatDescription: format, sampleTiming: &timing, sampleBufferOut: &sample)
        return sample
    }
}
