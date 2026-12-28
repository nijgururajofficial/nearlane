import CryptoKit
import Foundation

extension Data {
    public init?(base64URL string: String) {
        var s = string.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        s += String(repeating: "=", count: (4 - s.count % 4) % 4)
        self.init(base64Encoded: s)
    }
    public var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    static func random(_ count: Int) -> Data {
        SymmetricKey(size: .init(bitCount: count * 8)).withUnsafeBytes { Data($0) }
    }
}

/// SHA-256 of a peer's DER SubjectPublicKeyInfo. This is the device identity everywhere.
public struct Fingerprint: Hashable, Codable, Sendable, CustomStringConvertible {
    public let bytes: Data
    public init?(_ bytes: Data) {
        guard bytes.count == 32 else { return nil }
        self.bytes = bytes
    }
    public init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        guard let data = Data(base64URL: try c.decode(String.self)), data.count == 32 else {
            throw DecodingError.dataCorruptedError(in: c, debugDescription: "bad fingerprint")
        }
        bytes = data
    }
    public func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        try c.encode(bytes.base64URL)
    }
    public var description: String { bytes.base64URL }
    /// Short public tag used in the Bonjour instance name. Not a trust decision.
    public var serviceTag: String { bytes.prefix(8).map { String(format: "%02x", $0) }.joined() }
    /// Human-readable prefix for comparing devices by eye.
    public var display: String {
        stride(from: 0, to: 16, by: 4).map { i in
            bytes[(bytes.startIndex + i)..<(bytes.startIndex + i + 4)].map { String(format: "%02X", $0) }.joined()
        }.joined(separator: " ")
    }
}

/// HMAC-SHA256 pairing maths, checked against `protocol/pairing-vectors.json`.
public struct PairingSecrets {
    let secret: SymmetricKey
    let mac: Fingerprint
    let phone: Fingerprint

    public init(secret: Data, mac: Fingerprint, phone: Fingerprint) {
        self.secret = SymmetricKey(data: secret)
        self.mac = mac
        self.phone = phone
    }

    private func input(_ label: String, _ nonces: [Data]) -> Data {
        nonces.reduce(Data(label.utf8) + [0] + mac.bytes + phone.bytes, +)
    }
    public func phoneProof(phoneNonce: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: input("nearlane/1 phone", [phoneNonce]), using: secret))
    }
    public func verifyPhoneProof(_ proof: Data, phoneNonce: Data) -> Bool {
        HMAC<SHA256>.isValidAuthenticationCode(
            proof, authenticating: input("nearlane/1 phone", [phoneNonce]), using: secret)
    }
    public func macProof(phoneNonce: Data, macNonce: Data) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: input("nearlane/1 mac", [phoneNonce, macNonce]), using: secret))
    }
    public func code(phoneNonce: Data, macNonce: Data) -> String {
        let mac = Data(HMAC<SHA256>.authenticationCode(
            for: input("nearlane/1 code", [phoneNonce, macNonce]), using: secret))
        return String(format: "%06d", mac.prefix(4).reduce(0) { $0 << 8 | Int($1) } % 1_000_000)
    }
}

/// The secret must not reach a log, not even as part of a snapshot that holds this.
extension PairingPayload: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "PairingPayload(hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}

/// Contents of the QR code: `nearlane://pair?v=1&fp=…&s=…&n=…&h=…&p=…`
public struct PairingPayload: Equatable, Sendable {
    public var fingerprint: Fingerprint
    public var secret: Data
    public var name: String
    public var hosts: [String]
    public var port: UInt16

    public init(fingerprint: Fingerprint, secret: Data, name: String, hosts: [String], port: UInt16) {
        self.fingerprint = fingerprint
        self.secret = secret
        self.name = name
        self.hosts = hosts
        self.port = port
    }

    public var url: String {
        var unreserved = CharacterSet.alphanumerics.intersection(CharacterSet(charactersIn: "\u{0}"..."\u{7f}"))
        unreserved.insert(charactersIn: "-._~")
        let encodedName = name.addingPercentEncoding(withAllowedCharacters: unreserved) ?? ""
        return "nearlane://pair?v=\(NearlaneProtocol.version)&fp=\(fingerprint)&s=\(secret.base64URL)"
            + "&n=\(encodedName)&h=\(hosts.joined(separator: ","))&p=\(port)"
    }
}
