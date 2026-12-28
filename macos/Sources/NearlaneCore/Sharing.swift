import CryptoKit
import Foundation

/// Decides which clipboard changes cross the link. See "Clipboard" in PROTOCOL.md for how this stops loops.
public struct ClipboardGate: Sendable {
    public static let maxBytes = 128 * 1024
    private let origin: String
    private var last: String?

    public init(origin: Fingerprint) { self.origin = origin.description }

    static func hash(_ text: String) -> String { Data(SHA256.hash(data: Data(text.utf8))).base64URL }

    public static func fits(_ text: String) -> Bool { !text.isEmpty && text.utf8.count <= maxBytes }

    /// The message for text copied here, or nil when the other side has it already or it should not be sent.
    /// Call `delivered` once it has arrived. Until then the same text can be sent again.
    public func outgoing(_ text: String) -> ClipboardPush? {
        guard Self.fits(text) else { return nil }
        let hash = Self.hash(text)
        guard hash != last else { return nil }
        return ClipboardPush(text: text, origin: origin, hash: hash)
    }

    /// The other side has this now.
    public mutating func delivered(_ push: ClipboardPush) { last = push.hash }

    /// The text to put on this clipboard, or nil when it is our own, already here, too long or damaged.
    public mutating func incoming(_ push: ClipboardPush) -> String? {
        guard push.origin != origin, push.hash != last || push.asked == true, Self.fits(push.text), Self.hash(push.text) == push.hash else { return nil }
        last = push.hash
        return push.text
    }

    /// Text placed on this clipboard that the other side already has.
    public mutating func note(_ text: String) { last = Self.hash(text) }
}

public enum WebLink {
    /// The first web address in the text. Other schemes are never offered, because opening them can start apps.
    public static func first(in text: String) -> URL? {
        guard let range = text.range(of: #"(?i)\bhttps?://[^\s<>"]+"#, options: .regularExpression) else { return nil }
        var link = text[range]
        while let end = link.last, ".,;:!?'".contains(end) || end == ")" && !link.contains("(") { link.removeLast() }
        guard let url = URL(string: String(link)), let host = url.host(), !host.isEmpty else { return nil }
        return url
    }
}

public enum ToolEvent: Sendable {
    case clipboard(Fingerprint, ClipboardPush)
    case shared(Fingerprint, text: String)
    case status(Fingerprint, DeviceStatus)
    case sound(Fingerprint, SoundState)
    case ringing(Fingerprint, Bool)
    case wallpaper(Fingerprint, WallpaperState)
    case photosChanged(Fingerprint)
    /// Someone at the phone wants to show its camera or screen. `startVideo` accepts.
    case videoOffered(Fingerprint, VideoSource)
    case video(Fingerprint, VideoState)
}
