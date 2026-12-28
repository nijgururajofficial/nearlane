import CryptoKit
import Foundation
import Security

public enum IdentityError: Error { case invalidKey, invalidCertificate, noIdentity }

/// The Mac's long-lived P-256 key, wrapped in a self-signed certificate for TLS.
///
/// Nobody validates the certificate's names or dates. Peers pin the public key.
public struct DeviceIdentity {
    public let fingerprint: Fingerprint
    let secIdentity: SecIdentity

    public static func generateKey() -> Data { P256.Signing.PrivateKey().rawRepresentation }

    public init(rawPrivateKey: Data) throws {
        let key = try P256.Signing.PrivateKey(rawRepresentation: rawPrivateKey)
        fingerprint = Fingerprint(Data(SHA256.hash(data: key.publicKey.derRepresentation)))!
        let attributes: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeyClass: kSecAttrKeyClassPrivate,
            kSecAttrKeySizeInBits: 256,
        ]
        guard let secKey = SecKeyCreateWithData(key.x963Representation as CFData, attributes as CFDictionary, nil)
        else { throw IdentityError.invalidKey }
        guard let cert = SecCertificateCreateWithData(nil, try Self.selfSigned(key) as CFData)
        else { throw IdentityError.invalidCertificate }
        guard let identity = SecIdentityCreate(nil, cert, secKey) else { throw IdentityError.noIdentity }
        secIdentity = identity
    }

    /// Fingerprint of a peer's leaf certificate key. Only P-256 keys are accepted.
    static func fingerprint(of certificate: SecCertificate) -> Fingerprint? {
        guard let key = SecCertificateCopyKey(certificate),
              let point = SecKeyCopyExternalRepresentation(key, nil) as Data?,
              let publicKey = try? P256.Signing.PublicKey(x963Representation: point)
        else { return nil }
        return Fingerprint(Data(SHA256.hash(data: publicKey.derRepresentation)))
    }

    // MARK: Minimal X.509 v3 encoder

    private static func der(_ tag: UInt8, _ parts: Data...) -> Data {
        let body = parts.reduce(Data(), +)
        var out = Data([tag])
        switch body.count {
        case ..<0x80: out.append(UInt8(body.count))
        case ..<0x100: out.append(contentsOf: [0x81, UInt8(body.count)])
        default: out.append(contentsOf: [0x82, UInt8(body.count >> 8), UInt8(body.count & 0xff)])
        }
        return out + body
    }

    private static func selfSigned(_ key: P256.Signing.PrivateKey) throws -> Data {
        let ecdsaSHA256 = der(0x30, Data([0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02]))
        let commonName = der(0x30, Data([0x06, 0x03, 0x55, 0x04, 0x03]), der(0x0c, Data("Nearlane".utf8)))
        let name = der(0x30, der(0x31, commonName))
        let validity = der(0x30, der(0x17, Data("250101000000Z".utf8)), der(0x18, Data("20991231235959Z".utf8)))
        // Serial derived from the key so the same key always yields the same certificate subject and serial.
        var serial = Data(SHA256.hash(data: key.publicKey.rawRepresentation).prefix(16))
        serial[0] = serial[0] & 0x7f | 0x40
        let tbs = der(0x30, der(0xa0, der(0x02, Data([2]))), der(0x02, serial), ecdsaSHA256,
                      name, validity, name, key.publicKey.derRepresentation)
        let signature = try key.signature(for: tbs).derRepresentation
        return der(0x30, tbs, ecdsaSHA256, der(0x03, Data([0]), signature))
    }
}
