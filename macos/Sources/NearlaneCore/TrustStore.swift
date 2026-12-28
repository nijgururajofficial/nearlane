import Foundation
import Security

/// A phone the user has paired. `fingerprint` is the pin.
public struct TrustedDevice: Codable, Equatable, Identifiable, Sendable {
    public var fingerprint: Fingerprint
    public var name: String
    public var pairedAt: Date
    public var lastSeen: Date
    public var id: Fingerprint { fingerprint }
}

/// Small secret blobs. Keychain in the app, plain files in tests.
public protocol SecretStorage {
    func read(_ name: String) throws -> Data?
    func write(_ name: String, _ data: Data) throws
}

public struct KeychainError: Error, LocalizedError {
    public let status: OSStatus
    public var errorDescription: String? {
        (SecCopyErrorMessageString(status, nil) as String?) ?? "Keychain error \(status)"
    }
}

public struct KeychainStorage: SecretStorage {
    private let service: String
    public init(service: String = "app.nearlane.mac") { self.service = service }

    private func query(_ name: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: name,
         kSecAttrSynchronizable: false]
    }

    public func read(_ name: String) throws -> Data? {
        var q = query(name)
        q[kSecReturnData] = true
        var result: CFTypeRef?
        switch SecItemCopyMatching(q as CFDictionary, &result) {
        case errSecSuccess: return result as? Data
        case errSecItemNotFound: return nil
        case let status: throw KeychainError(status: status)
        }
    }

    public func write(_ name: String, _ data: Data) throws {
        var status = SecItemUpdate(query(name) as CFDictionary, [kSecValueData: data] as CFDictionary)
        if status == errSecItemNotFound {
            var q = query(name)
            q[kSecValueData] = data
            q[kSecAttrLabel] = "Nearlane \(name)"
            q[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(q as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw KeychainError(status: status) }
    }
}

/// Development and test storage. Keeps the private key in a plain file, so release builds never use it.
public struct FileStorage: SecretStorage {
    private let directory: URL
    public init(directory: URL) throws {
        self.directory = directory
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
    }
    public func read(_ name: String) throws -> Data? {
        let url = directory.appending(path: name)
        return FileManager.default.fileExists(atPath: url.path) ? try Data(contentsOf: url) : nil
    }
    public func write(_ name: String, _ data: Data) throws {
        let url = directory.appending(path: name)
        try data.write(to: url, options: .atomic)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
}

/// Identity key, pinned phones and the last listening port.
public final class TrustStore {
    private struct Saved: Codable { var devices: [TrustedDevice] = []; var port: UInt16? }
    private let storage: SecretStorage
    private var saved: Saved
    public let identity: DeviceIdentity

    public init(storage: SecretStorage) throws {
        self.storage = storage
        if let key = try storage.read("identity") {
            identity = try DeviceIdentity(rawPrivateKey: key)
        } else {
            let key = DeviceIdentity.generateKey()
            identity = try DeviceIdentity(rawPrivateKey: key)
            try storage.write("identity", key)
        }
        saved = try storage.read("trusted-devices").map { try JSONDecoder().decode(Saved.self, from: $0) } ?? Saved()
    }

    public var devices: [TrustedDevice] { saved.devices }
    public func device(_ fp: Fingerprint) -> TrustedDevice? { saved.devices.first { $0.fingerprint == fp } }

    public func save(_ device: TrustedDevice) throws {
        var next = saved
        next.devices.removeAll { $0.fingerprint == device.fingerprint }
        next.devices.append(device)
        try commit(next)
    }
    public func remove(_ fp: Fingerprint) throws {
        var next = saved
        next.devices.removeAll { $0.fingerprint == fp }
        try commit(next)
    }
    var port: UInt16? { saved.port }
    func setPort(_ port: UInt16) throws {
        guard saved.port != port else { return }
        var next = saved
        next.port = port
        try commit(next)
    }
    private func commit(_ next: Saved) throws {
        try storage.write("trusted-devices", JSONEncoder().encode(next))
        saved = next
    }
}
