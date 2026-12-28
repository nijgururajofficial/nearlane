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
    public init() {}

    public mutating func append(_ data: Data) { buffer.append(data) }

    public mutating func next() throws -> Frame? {
        guard buffer.count >= 5 else { return nil }
        let length = buffer.prefix(4).reduce(0) { $0 << 8 | Int($1) }
        guard (1...NearlaneProtocol.maxFrameLength).contains(length) else { throw FrameError.badLength(length) }
        guard buffer.count >= 4 + length else { return nil }
        let start = buffer.startIndex
        let rawKind = buffer[start + 4]
        guard let kind = FrameKind(rawValue: rawKind) else { throw FrameError.unknownKind(rawKind) }
        let body = Data(buffer[(start + 5)..<(start + 4 + length)])
        buffer = Data(buffer[(start + 4 + length)...])
        return Frame(kind: kind, body: body)
    }
}
