import CoreMedia
import Foundation

/// One picture from the phone, still compressed.
public struct VideoFrame: Equatable, Sendable {
    public var number: Int
    public var keyframe: Bool
    /// Clockwise quarter turns that show it upright, 0 to 3.
    public var turns: Int
    /// H.264 in Annex B format. Keyframes start with their parameter sets.
    public var data: Data
}

/// Joins the parts of a picture. See "Camera and screen" in PROTOCOL.md for the layout.
struct VideoAssembler {
    enum Failure: Error { case malformed }
    static let ackEvery = 4
    private static let header = 6
    /// Far more than a phone's encoder makes, so a broken phone can't fill the memory.
    private static let maxBytes = 16 << 20
    private var partial: VideoFrame?

    /// Returns the picture once its last part is here.
    mutating func add(_ body: Data) throws -> VideoFrame? {
        guard body.count > Self.header else { throw Failure.malformed }
        let bytes = [UInt8](body.prefix(Self.header))
        let number = bytes[2...].reduce(0) { $0 << 8 | Int($1) }
        var frame = VideoFrame(number: number, keyframe: bytes[0] & 1 != 0, turns: Int(bytes[1] & 3), data: Data())
        if let partial {
            guard partial.number == number else { throw Failure.malformed }
            frame = partial
        }
        frame.data.append(body.dropFirst(Self.header))
        guard frame.data.count <= Self.maxBytes else { throw Failure.malformed }
        let more = bytes[0] & 2 != 0
        partial = more ? frame : nil
        return more ? nil : frame
    }
}

/// Turns the phone's H.264 into samples macOS can decode and show.
public struct H264Reader {
    private var format: CMVideoFormatDescription?
    public init() {}

    /// Size of the picture before it is turned upright.
    public var size: CGSize? {
        format.map { CMVideoFormatDescriptionGetPresentationDimensions($0, usePixelAspectRatio: true, useCleanAperture: true) }
    }

    /// Forget the stream so far. Nothing decodes until the next keyframe.
    public mutating func reset() { format = nil }

    /// Returns nil until a keyframe has arrived, and for pictures that make no sense.
    public mutating func sample(_ frame: VideoFrame) -> CMSampleBuffer? {
        var sps: Data?, pps: Data?, picture = Data()
        for unit in Self.units(frame.data) {
            switch unit[unit.startIndex] & 0x1f {
            case 7: sps = unit
            case 8: pps = unit
            case 9: break // Marks where a picture starts, which the frames already do.
            default:
                withUnsafeBytes(of: UInt32(unit.count).bigEndian) { picture.append(contentsOf: $0) }
                picture.append(unit)
            }
        }
        if let sps, let pps { format = Self.format(sps, pps) }
        guard let format, !picture.isEmpty else { return nil }

        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: picture.count, blockAllocator: nil, customBlockSource: nil,
                                                 offsetToData: 0, dataLength: picture.count, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block) == noErr,
              let block, picture.withUnsafeBytes({
                  CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: picture.count)
              }) == noErr else { return nil }
        var sample: CMSampleBuffer?
        var size = picture.count
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        guard CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 1,
                                        sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample) == noErr,
              let sample else { return nil }
        if let all = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) as? [NSMutableDictionary], let first = all.first {
            // Shown on arrival. Waiting for a clock would only add delay.
            first[kCMSampleAttachmentKey_DisplayImmediately] = true
            first[kCMSampleAttachmentKey_NotSync] = !frame.keyframe
        }
        return sample
    }

    private static func format(_ sps: Data, _ pps: Data) -> CMVideoFormatDescription? {
        var format: CMVideoFormatDescription?
        let status = sps.withUnsafeBytes { sps in
            pps.withUnsafeBytes { pps in
                let sets = [sps.bindMemory(to: UInt8.self).baseAddress!, pps.bindMemory(to: UInt8.self).baseAddress!]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: nil, parameterSetCount: 2, parameterSetPointers: sets,
                                                                          parameterSetSizes: [sps.count, pps.count], nalUnitHeaderLength: 4, formatDescriptionOut: &format)
            }
        }
        guard status == noErr, let format else { return nil }
        // Android draws in sRGB and only labels it as video. Read as video, macOS would show it too pale.
        var details = CMFormatDescriptionGetExtensions(format) as? [CFString: Any] ?? [:]
        details[kCMFormatDescriptionExtension_TransferFunction] = kCMFormatDescriptionTransferFunction_sRGB
        let size = CMVideoFormatDescriptionGetDimensions(format)
        var corrected: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreate(allocator: nil, codecType: kCMVideoCodecType_H264, width: size.width, height: size.height,
                                       extensions: details as CFDictionary, formatDescriptionOut: &corrected)
        return corrected ?? format
    }

    /// Splits at `00 00 01`, with any zeros before it, and drops empty units.
    static func units(_ data: Data) -> [Data] {
        let ranges: [Range<Int>] = data.withUnsafeBytes { bytes in
            var found: [Range<Int>] = [], start: Int?, zeros = 0
            for (at, byte) in bytes.enumerated() {
                if byte == 1, zeros >= 2 {
                    if let start, at - zeros > start { found.append(start..<at - zeros) }
                    start = at + 1
                }
                zeros = byte == 0 ? zeros + 1 : 0
            }
            if let start, bytes.count - zeros > start { found.append(start..<bytes.count - zeros) }
            return found
        }
        return ranges.map { data.subdata(in: data.startIndex + $0.lowerBound..<data.startIndex + $0.upperBound) }
    }
}

/// Keeps a slow decoder from falling further and further behind. Once too many pictures wait, the rest are dropped until
/// one that can be drawn without them.
public final class FrameGate: @unchecked Sendable {
    private let lock = NSLock()
    private let limit: Int
    private var waiting = 0
    private var dropping = false

    public init(limit: Int = 12) { self.limit = limit }

    /// Whether to decode this one. Call `leave` when that is finished.
    public func enter(keyframe: Bool) -> Bool {
        lock.withLock {
            if waiting >= limit { dropping = true }
            if dropping {
                guard keyframe, waiting < limit else { return false }
                dropping = false
            }
            waiting += 1
            return true
        }
    }

    public func leave() { lock.withLock { waiting -= 1 } }
}
