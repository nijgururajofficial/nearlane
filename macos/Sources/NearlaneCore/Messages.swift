import Foundation

/// Protocol constants. The shared contract is `protocol/PROTOCOL.md` and `protocol/messages.json`.
public enum NearlaneProtocol {
    public static let version = 1
    public static let supportedVersions = 1...1
    public static let bonjourType = "_nearlane._tcp"
    public static let alpn = "nearlane/1"
    public static let maxFrameLength = 1 << 20
    public static let pingInterval: TimeInterval = 15
    public static let idleTimeout: TimeInterval = 40
    /// While the phone's screen is off, because every message wakes it.
    public static let relaxedPingInterval: TimeInterval = 60
    public static let relaxedIdleTimeout: TimeInterval = 150
}

/// Every message type in protocol version 1. Raw values are wire names.
public enum MessageType: String, Codable, CaseIterable, Sendable {
    // Connection
    case hello, helloAck = "hello.ack", error, ping, pong, echo, echoReply = "echo.reply"
    // Pairing and trust
    case pairRequest = "pair.request", pairChallenge = "pair.challenge"
    case pairConfirm = "pair.confirm", pairReject = "pair.reject"
    case unpair, unpairAck = "unpair.ack", bye
    // Notifications
    case notificationState = "notification.state"
    case notificationPosted = "notification.posted", notificationRemoved = "notification.removed"
    case notificationDismiss = "notification.dismiss", notificationAction = "notification.action"
    case notificationResult = "notification.result", notificationMute = "notification.mute"
    case appsList = "apps.list", appsListResult = "apps.list.result", appsMute = "apps.mute"
    case iconGet = "icon.get", iconData = "icon.data"
    // Clipboard, sharing, status and ring
    case clipboardPush = "clipboard.push", clipboardResult = "clipboard.result"
    case shareText = "share.text", shareAck = "share.ack"
    case deviceStatus = "device.status"
    case soundState = "sound.state", soundSet = "sound.set"
    case ringStart = "ring.start", ringStop = "ring.stop", ringState = "ring.state"
    case wallpaperState = "wallpaper.state", wallpaperGet = "wallpaper.get", wallpaperData = "wallpaper.data"
    // Files and photos
    case fileOffer = "file.offer", fileAccept = "file.accept", fileReject = "file.reject"
    case fileComplete = "file.complete", fileResult = "file.result", fileCancel = "file.cancel", fileRetry = "file.retry"
    case photosList = "photos.list", photosListResult = "photos.list.result", photosGet = "photos.get"
    case photosImage = "photos.image", photosImageData = "photos.image.data", photosChanged = "photos.changed"
    // Camera and screen
    case videoOffer = "video.offer", videoStart = "video.start", videoState = "video.state"
    case videoStop = "video.stop", videoKeyframe = "video.keyframe", videoAck = "video.ack"
    case videoTouch = "video.touch", videoType = "video.type", videoKey = "video.key"
}

public protocol MessagePayload: Codable, Equatable, Sendable {}

public struct EmptyPayload: MessagePayload { public init() {} }

public struct Hello: MessagePayload {
    public enum Intent: String, Codable, Sendable { case session, pair }
    public var minVersion: Int, maxVersion: Int
    public var name: String, platform: String, appVersion: String
    public var intent: Intent
}
public struct HelloAck: MessagePayload {
    public var version: Int
    public var name: String, platform: String, appVersion: String
}
public struct ErrorPayload: MessagePayload {
    public var code: String, message: String
    /// The versions this Mac supports, with `incompatible_version`.
    public var minVersion: Int?, maxVersion: Int?
}
public struct Bye: MessagePayload {
    public enum Reason: String, Codable, Sendable { case sleep, quit }
    public var reason: Reason
}
public enum ErrorCode {
    public static let notPaired = "not_paired"
    public static let incompatibleVersion = "incompatible_version"
    public static let pairingUnavailable = "pairing_unavailable"
    public static let badProof = "bad_proof"
    public static let unexpectedMessage = "unexpected_message"
    public static let unsupportedType = "unsupported_type"
    public static let badRequest = "bad_request"
    /// The person at the other device has turned this off.
    public static let notAllowed = "not_allowed"
}
public struct Echo: MessagePayload {
    public var text: String
    public var sentAt: Int64
    public init(text: String, sentAt: Int64) { self.text = text; self.sentAt = sentAt }
}
public struct PairProof: MessagePayload { public var nonce: String, proof: String }
extension PairProof: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "PairProof(hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}
public struct PairReject: MessagePayload { public var reason: String }

// MARK: Notifications

public struct NotificationActionInfo: MessagePayload, Hashable {
    public var id: String, title: String
    public var reply: Bool
}
public struct NotificationPosted: MessagePayload {
    public var key: String, app: String, packageName: String
    public var title: String?, text: String?
    public var postedAt: Int64
    public var silent: Bool
    public var icon: String?
    public var actions: [NotificationActionInfo]
}
/// What the person typed or received must not reach a log through string interpolation, `print` or `dump`.
extension NotificationPosted: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "NotificationPosted(\(packageName), content hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["packageName": packageName]) }
}
public struct NotificationKey: MessagePayload { public var key: String }
public struct MutedApp: MessagePayload, Hashable {
    public var packageName: String, app: String
    public init(packageName: String, app: String) { self.packageName = packageName; self.app = app }
}
public struct NotificationState: MessagePayload {
    public var access: Bool
    public var active: [String]
    public var muted: [MutedApp]
}
public struct NotificationAction: MessagePayload {
    public var key: String, action: String
    public var text: String?
}
extension NotificationAction: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "NotificationAction(\(action), text hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["action": action]) }
}
public struct NotificationResult: MessagePayload { public var status: String }
public struct NotificationMute: MessagePayload { public var packageName: String; public var muted: Bool }
public struct AppInfo: MessagePayload, Hashable { public var packageName: String, app: String; public var icon: String? }
public struct AppsListResult: MessagePayload { public var apps: [AppInfo] }
public struct AppsMute: MessagePayload { public var packageNames: [String]; public var muted: Bool }
public struct IconGet: MessagePayload { public var hash: String }
public struct IconData: MessagePayload { public var hash: String, png: String }

// MARK: Clipboard, sharing, status and ring

public struct ClipboardPush: MessagePayload {
    public var text: String, origin: String, hash: String
    /// Someone chose to send it, so it replaces the clipboard even if it was the last text that crossed.
    public var asked: Bool?
}
extension ClipboardPush: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "ClipboardPush(content hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}
public struct ClipboardResult: MessagePayload { public var status: String }
public struct ShareText: MessagePayload { public var text: String }
extension ShareText: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "ShareText(content hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}
public struct DeviceStatus: MessagePayload {
    /// The screen is off, so the Mac should write less often.
    public var idle: Bool?
    public var batteryPercent: Int
    public var charging: Bool, pluggedIn: Bool
    public var model: String, osVersion: String
    public var network: String
    public var signalDbm: Int?
    public var storageFreeBytes: Int64?, storageTotalBytes: Int64?
    public var bluetooth: Bool?
    /// `on`, `airplane` or `none`.
    public var mobile: String?
    public var carrier: String?
    /// 0 to 4.
    public var mobileBars: Int?
    /// What this Mac may not do, by `PhoneFeature`. Missing from phones that can't say.
    public var blocked: [String]?
}
extension DeviceStatus {
    public func allows(_ feature: PhoneFeature) -> Bool { blocked?.contains(feature.rawValue) != true }
}
/// What someone can switch off on the phone for their Mac. Raw values are wire names.
public enum PhoneFeature: String, CaseIterable, Sendable {
    case notificationActions = "notification_actions", files, photos, photoOriginals = "photo_originals", text, ring, sound
}
public enum SoundMode: String, Codable, CaseIterable, Sendable { case sound, vibrate, silent }
public struct SoundState: MessagePayload { public var mode: SoundMode; public var doNotDisturb: Bool, canChange: Bool }
public struct SoundSet: MessagePayload { public var mode: SoundMode?; public var doNotDisturb: Bool? }
public struct RingState: MessagePayload { public var ringing: Bool }
/// `hash` is nil when there is no picture to fetch. `colors` are `#RRGGBB`.
public struct WallpaperState: MessagePayload { public var hash: String?; public var colors: [String] }
public struct WallpaperGet: MessagePayload { public var hash: String }
public struct WallpaperData: MessagePayload { public var hash: String, jpeg: String }

// MARK: Files and photos

public struct FileOffer: MessagePayload {
    public var transferId: String, name: String
    public var size: Int64
    public var mimeType: String
    /// The sender can go on from the middle.
    public var resume: Bool?
}
/// Also the payload of `file.retry`.
public struct FileAccept: MessagePayload {
    public var transferId: String
    /// What the receiver already has from an earlier attempt, and its SHA-256.
    public var offset: Int64?, sha256: String?
}
public struct FileResult: MessagePayload { public var transferId: String, status: String }
public struct FileStop: MessagePayload { public var transferId: String, reason: String }
public struct FileComplete: MessagePayload { public var transferId: String, sha256: String }
public struct PhotosList: MessagePayload { public var limit: Int, offset: Int }
public struct PhotoInfo: MessagePayload {
    public var id: String, name: String
    public var takenAt: Int64
    public var width: Int, height: Int
    public var size: Int64
    public var mimeType: String
}
public struct PhotosListResult: MessagePayload {
    /// `all`, `limited` or `none`.
    public var access: String
    public var photos: [PhotoInfo]
}
public struct PhotosImage: MessagePayload { public var id: String, maxPixels: Int }
public struct PhotosImageData: MessagePayload { public var id: String, jpeg: String }
public struct PhotosGet: MessagePayload { public var id: String, transferId: String }

/// File names say a lot about a person, so they stay out of strings too.
extension FileOffer: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "FileOffer(\(size) bytes, name hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["size": size]) }
}
extension PhotoInfo: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "PhotoInfo(\(size) bytes, name hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: ["size": size]) }
}

// MARK: Camera and screen

public enum VideoSource: String, Codable, Sendable { case camera, screen }
public enum CameraFacing: String, Codable, Sendable { case back, front }
public struct VideoOffer: MessagePayload { public var source: VideoSource }
public struct VideoStart: MessagePayload { public var source: VideoSource; public var facing: CameraFacing? }
public struct VideoState: MessagePayload {
    public enum State: String, Codable, Sendable { case waiting, live, ended }
    public var source: VideoSource
    public var state: State
    /// With `ended`: `declined`, `no_permission`, `no_answer`, `stopped` or `failed`.
    public var reason: String?
    public var facing: CameraFacing?
    /// For the live screen: whether this Mac may tap and type on it. Missing from phones that can't do it yet.
    public var control: Bool?
}
public struct VideoAck: MessagePayload { public var frame: Int }
/// One finger. `x` and `y` go from 0 to 1 across the upright picture, from its top left.
public struct VideoTouch: MessagePayload {
    public enum Phase: String, Codable, Sendable { case down, move, up }
    public var phase: Phase, x: Double, y: Double
    public init(_ phase: Phase, x: Double, y: Double) { self.phase = phase; self.x = x; self.y = y }
}
public struct VideoType: MessagePayload { public var text: String }
extension VideoType: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    public var description: String { "VideoType(content hidden)" }
    public var debugDescription: String { description }
    public var customMirror: Mirror { Mirror(self, children: []) }
}
public struct VideoKey: MessagePayload {
    public enum Key: String, Codable, Sendable {
        case back, home, recents, enter, tab, delete, left, right, up, down
        case forwardDelete = "forward_delete", selectAll = "select_all"
    }
    public var key: Key
}

extension MessageType {
    public var payloadType: any MessagePayload.Type {
        switch self {
        case .hello: Hello.self
        case .helloAck: HelloAck.self
        case .error: ErrorPayload.self
        case .echo, .echoReply: Echo.self
        case .bye: Bye.self
        case .pairRequest, .pairChallenge: PairProof.self
        case .pairReject: PairReject.self
        case .ping, .pong, .pairConfirm, .unpair, .unpairAck, .ringStart, .ringStop, .shareAck, .photosChanged, .appsList,
             .videoStop, .videoKeyframe: EmptyPayload.self
        case .notificationPosted: NotificationPosted.self
        case .notificationRemoved, .notificationDismiss: NotificationKey.self
        case .notificationState: NotificationState.self
        case .notificationAction: NotificationAction.self
        case .notificationResult: NotificationResult.self
        case .notificationMute: NotificationMute.self
        case .appsListResult: AppsListResult.self
        case .appsMute: AppsMute.self
        case .soundState: SoundState.self
        case .soundSet: SoundSet.self
        case .iconGet: IconGet.self
        case .iconData: IconData.self
        case .clipboardPush: ClipboardPush.self
        case .clipboardResult: ClipboardResult.self
        case .shareText: ShareText.self
        case .ringState: RingState.self
        case .wallpaperState: WallpaperState.self
        case .wallpaperGet: WallpaperGet.self
        case .wallpaperData: WallpaperData.self
        case .fileOffer: FileOffer.self
        case .fileAccept, .fileRetry: FileAccept.self
        case .fileResult: FileResult.self
        case .fileReject, .fileCancel: FileStop.self
        case .fileComplete: FileComplete.self
        case .photosList: PhotosList.self
        case .photosListResult: PhotosListResult.self
        case .photosGet: PhotosGet.self
        case .photosImage: PhotosImage.self
        case .photosImageData: PhotosImageData.self
        case .deviceStatus: DeviceStatus.self
        case .videoOffer: VideoOffer.self
        case .videoStart: VideoStart.self
        case .videoState: VideoState.self
        case .videoAck: VideoAck.self
        case .videoTouch: VideoTouch.self
        case .videoType: VideoType.self
        case .videoKey: VideoKey.self
        }
    }
}

// MARK: Envelope

/// `{"v":1,"id":"…","type":"…","re":"…","payload":{…}}`
public struct Envelope<P: MessagePayload>: Codable {
    public var v: Int
    public var id: String
    public var type: MessageType
    public var re: String?
    public var payload: P
}

/// An envelope whose payload has not been decoded yet.
public struct IncomingMessage {
    private struct Header: Decodable { var v: Int; var id: String; var type: String; var re: String? }
    private struct Body<P: MessagePayload>: Decodable { var payload: P }

    public let version: Int
    public let id: String
    public let re: String?
    public let rawType: String
    /// nil when a newer peer sent a type this build does not know.
    public let type: MessageType?
    private let json: Data

    public init(json: Data) throws {
        let header = try JSONDecoder().decode(Header.self, from: json)
        version = header.v
        id = header.id
        re = header.re
        rawType = header.type
        type = MessageType(rawValue: header.type)
        self.json = json
    }

    public func payload<P: MessagePayload>(_: P.Type = P.self) throws -> P {
        try JSONDecoder().decode(Body<P>.self, from: json).payload
    }
}
