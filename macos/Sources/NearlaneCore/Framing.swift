import Foundation

/// Frame: UInt32 big-endian length of (kind + body), UInt8 kind, body.
public enum FrameKind: UInt8, Sendable {
    case json = 1
    /// Part of a file. See `FileChunk`.
    case binary = 2
    /// Part of a picture from the phone. See `VideoAssembler`.
    case video = 3
}

public struct Frame: Equatable, Sendable {
    public var kind: FrameKind
    public var body: Data
}

public enum FrameError: Error, Equatable { case badLength(Int), unknownKind(UInt8) }

public enum FrameCodec {
    public static func encode(_ kind: FrameKind, _ body: Data) -> Data {
        var out = Data(capacity: body.count + 5)
        withUnsafeBytes(of: UInt32(body.count + 1).bigEndian) { out.append(contentsOf: $0) }
        out.append(kind.rawValue)
        out.append(body)
        return out
    }
}

/// Reassembles frames from arbitrary TCP chunks.
public struct FrameDecoder {
    private var buffer = Data()
    /// How much of `buffer` has been returned already. Moving the rest forward for every frame would make many small
    /// frames in one chunk very slow.
    private var used = 0
    /// Longer frames are refused before they are collected.
    public var maxLength = NearlaneProtocol.maxFrameLength
    public init() {}

    public mutating func append(_ data: Data) {
        if used > 0 {
            buffer = used == buffer.count ? Data() : Data(buffer.dropFirst(used))
            used = 0
        }
        buffer.append(data)
    }

    public mutating func next() throws -> Frame? {
        guard buffer.count - used >= 5 else { return nil }
        let start = buffer.startIndex + used
        let length = buffer[start..<(start + 4)].reduce(0) { $0 << 8 | Int($1) }
        guard (1...maxLength).contains(length) else { throw FrameError.badLength(length) }
        let rawKind = buffer[start + 4]
        guard let kind = FrameKind(rawValue: rawKind) else { throw FrameError.unknownKind(rawKind) }
        guard buffer.count - used >= 4 + length else { return nil }
        used += 4 + length
        return Frame(kind: kind, body: Data(buffer[(start + 5)..<(start + 4 + length)]))
    }

    /// Forgets everything that has not been returned yet.
    public mutating func reset() { buffer = Data(); used = 0 }
}
