import CoreImage
import CoreMedia
import VideoToolbox

/// Decodes the phone's pictures and fits them, upright, into the webcam's fixed size with black around them.
/// Use it from one queue only.
public final class PictureComposer {
    private let pool = PhoneWebcam.makePool()
    private let context = CIContext(options: [.cacheIntermediates: false])
    private let colors = CGColorSpace(name: CGColorSpace.sRGB)!
    private var decoder: VTDecompressionSession?
    private var format: CMFormatDescription?

    public init() {}
    deinit { reset() }

    public func reset() {
        if let decoder { VTDecompressionSessionInvalidate(decoder) }
        decoder = nil
        format = nil
    }

    /// `turns` is clockwise quarter turns. Returns nil if the picture can't be decoded; the next keyframe starts afresh.
    public func compose(_ sample: CMSampleBuffer, turns: Int) -> CVPixelBuffer? {
        guard let decoded = decode(sample) else { reset(); return nil }
        return fit(decoded, turns: turns)
    }

    private func decode(_ sample: CMSampleBuffer) -> CVPixelBuffer? {
        guard let next = CMSampleBufferGetFormatDescription(sample) else { return nil }
        if decoder == nil || !CMFormatDescriptionEqual(next, otherFormatDescription: format) {
            reset()
            let wanted = [kCVPixelBufferIOSurfacePropertiesKey: [:], kCVPixelBufferMetalCompatibilityKey: true] as CFDictionary
            guard VTDecompressionSessionCreate(allocator: nil, formatDescription: next, decoderSpecification: nil, imageBufferAttributes: wanted,
                                               outputCallback: nil, decompressionSessionOut: &decoder) == noErr else { return nil }
            format = next
        }
        guard let decoder else { return nil }
        // Without the asynchronous flag the handler has run by the time this returns.
        nonisolated(unsafe) var picture: CVPixelBuffer?
        VTDecompressionSessionDecodeFrame(decoder, sampleBuffer: sample, flags: [], infoFlagsOut: nil) { status, _, image, _, _ in
            if status == noErr { picture = image }
        }
        return picture
    }

    func fit(_ picture: CVPixelBuffer, turns: Int) -> CVPixelBuffer? {
        guard let pool else { return nil }
        var made: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &made)
        guard let made else { return nil }
        let upright = CIImage(cvPixelBuffer: picture).oriented([.up, .right, .down, .left][turns & 3])
        let frame = CGRect(x: 0, y: 0, width: Int(PhoneWebcam.size.width), height: Int(PhoneWebcam.size.height))
        let scale = min(frame.width / upright.extent.width, frame.height / upright.extent.height)
        let scaled = upright.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let placed = scaled.transformed(by: CGAffineTransform(translationX: frame.midX - scaled.extent.midX, y: frame.midY - scaled.extent.midY))
        context.render(placed.composited(over: CIImage(color: .black)).cropped(to: frame), to: made, bounds: frame, colorSpace: colors)
        return made
    }
}
