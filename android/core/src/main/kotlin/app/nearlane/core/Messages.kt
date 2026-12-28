package app.nearlane.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.UUID

/** Protocol constants. The shared contract is `protocol/PROTOCOL.md` and `protocol/messages.json`. */
object Protocol {
    const val VERSION = 1
    const val MIN_VERSION = 1
    const val SERVICE_TYPE = "_nearlane._tcp"
    const val ALPN = "nearlane/1"
    const val MAX_FRAME = 1 shl 20
    const val PING_INTERVAL_MS = 15_000L
    const val IDLE_TIMEOUT_MS = 40_000
    /** While the phone's screen is off. */
    const val IDLE_PING_INTERVAL_MS = 60_000L
    const val IDLE_SILENCE_MS = 150_000

    val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
}

/** Every message type in protocol version 1. */
enum class MessageType(val wire: String, val serializer: KSerializer<*>) {
    HELLO("hello", Hello.serializer()),
    HELLO_ACK("hello.ack", HelloAck.serializer()),
    ERROR("error", ErrorPayload.serializer()),
    PING("ping", Empty.serializer()),
    PONG("pong", Empty.serializer()),
    ECHO("echo", Echo.serializer()),
    ECHO_REPLY("echo.reply", Echo.serializer()),
    PAIR_REQUEST("pair.request", PairProof.serializer()),
    PAIR_CHALLENGE("pair.challenge", PairProof.serializer()),
    PAIR_CONFIRM("pair.confirm", Empty.serializer()),
    PAIR_REJECT("pair.reject", PairReject.serializer()),
    UNPAIR("unpair", Empty.serializer()),
    UNPAIR_ACK("unpair.ack", Empty.serializer()),
    BYE("bye", Bye.serializer()),

    NOTIFICATION_STATE("notification.state", NotificationState.serializer()),
    NOTIFICATION_POSTED("notification.posted", NotificationPosted.serializer()),
    NOTIFICATION_REMOVED("notification.removed", NotificationKey.serializer()),
    NOTIFICATION_DISMISS("notification.dismiss", NotificationKey.serializer()),
    NOTIFICATION_ACTION("notification.action", NotificationAction.serializer()),
    NOTIFICATION_RESULT("notification.result", NotificationResult.serializer()),
    NOTIFICATION_MUTE("notification.mute", NotificationMute.serializer()),
    APPS_LIST("apps.list", Empty.serializer()),
    APPS_LIST_RESULT("apps.list.result", AppsListResult.serializer()),
    APPS_MUTE("apps.mute", AppsMute.serializer()),
    ICON_GET("icon.get", IconGet.serializer()),
    ICON_DATA("icon.data", IconData.serializer()),

    CLIPBOARD_PUSH("clipboard.push", ClipboardPush.serializer()),
    CLIPBOARD_RESULT("clipboard.result", ClipboardResult.serializer()),
    SHARE_TEXT("share.text", ShareText.serializer()),
    SHARE_ACK("share.ack", Empty.serializer()),
    DEVICE_STATUS("device.status", DeviceStatus.serializer()),
    SOUND_STATE("sound.state", SoundState.serializer()),
    SOUND_SET("sound.set", SoundSet.serializer()),
    RING_START("ring.start", Empty.serializer()),
    RING_STOP("ring.stop", Empty.serializer()),
    RING_STATE("ring.state", RingState.serializer()),
    WALLPAPER_STATE("wallpaper.state", WallpaperState.serializer()),
    WALLPAPER_GET("wallpaper.get", WallpaperGet.serializer()),
    WALLPAPER_DATA("wallpaper.data", WallpaperData.serializer()),

    FILE_OFFER("file.offer", FileOffer.serializer()),
    FILE_ACCEPT("file.accept", FileAccept.serializer()),
    FILE_REJECT("file.reject", FileStop.serializer()),
    FILE_COMPLETE("file.complete", FileComplete.serializer()),
    FILE_RESULT("file.result", FileResult.serializer()),
    FILE_CANCEL("file.cancel", FileStop.serializer()),
    FILE_RETRY("file.retry", FileAccept.serializer()),
    PHOTOS_LIST("photos.list", PhotosList.serializer()),
    PHOTOS_LIST_RESULT("photos.list.result", PhotosListResult.serializer()),
    PHOTOS_IMAGE("photos.image", PhotosImage.serializer()),
    PHOTOS_IMAGE_DATA("photos.image.data", PhotosImageData.serializer()),
    PHOTOS_GET("photos.get", PhotosGet.serializer()),
    PHOTOS_CHANGED("photos.changed", Empty.serializer()),

    VIDEO_OFFER("video.offer", VideoOffer.serializer()),
    VIDEO_START("video.start", VideoStart.serializer()),
    VIDEO_STATE("video.state", VideoState.serializer()),
    VIDEO_STOP("video.stop", Empty.serializer()),
    VIDEO_KEYFRAME("video.keyframe", Empty.serializer()),
    VIDEO_ACK("video.ack", VideoAck.serializer()),
    VIDEO_TOUCH("video.touch", VideoTouch.serializer()),
    VIDEO_TYPE("video.type", VideoType.serializer()),
    VIDEO_KEY("video.key", VideoKey.serializer());

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun of(wire: String) = byWire[wire]
    }
}

@Serializable class Empty
@Serializable enum class Intent { @SerialName("session") SESSION, @SerialName("pair") PAIR }
@Serializable data class Hello(
    val minVersion: Int, val maxVersion: Int, val name: String, val platform: String,
    val appVersion: String, val intent: Intent,
) {
    override fun toString() = "Hello($intent, name hidden)"
}
@Serializable data class HelloAck(val version: Int, val name: String, val platform: String, val appVersion: String) {
    override fun toString() = "HelloAck($version, name hidden)"
}
@Serializable data class ErrorPayload(
    val code: String, val message: String,
    /** The versions the Mac supports, with `incompatible_version`. */
    val minVersion: Int? = null, val maxVersion: Int? = null,
)
/** The Mac is about to stop answering. */
@Serializable data class Bye(val reason: String) { companion object { const val SLEEP = "sleep"; const val QUIT = "quit" } }
@Serializable data class Echo(val text: String, val sentAt: Long)
@Serializable data class PairProof(val nonce: String, val proof: String) { override fun toString() = "PairProof(hidden)" }
@Serializable data class PairReject(val reason: String)

@Serializable data class NotificationActionInfo(val id: String, val title: String, val reply: Boolean)
@Serializable data class NotificationPosted(
    val key: String, val app: String, val packageName: String, val title: String? = null, val text: String? = null,
    val postedAt: Long, val silent: Boolean, val icon: String? = null, val actions: List<NotificationActionInfo> = emptyList(),
) {
    /** Content must not reach a log or a crash report through string formatting. */
    override fun toString() = "NotificationPosted($packageName, content hidden)"
}
@Serializable data class NotificationKey(val key: String)
@Serializable data class MutedApp(val packageName: String, val app: String)
@Serializable data class NotificationState(val access: Boolean, val active: List<String>, val muted: List<MutedApp>)
@Serializable data class NotificationAction(val key: String, val action: String, val text: String? = null) {
    override fun toString() = "NotificationAction($action, text hidden)"
}
@Serializable data class NotificationResult(val status: String)
@Serializable data class NotificationMute(val packageName: String, val muted: Boolean)
@Serializable data class AppInfo(val packageName: String, val app: String, val icon: String? = null)
@Serializable data class AppsListResult(val apps: List<AppInfo>)
@Serializable data class AppsMute(val packageNames: List<String>, val muted: Boolean)
@Serializable data class IconGet(val hash: String)
@Serializable data class IconData(val hash: String, val png: String)
/** [asked]: someone chose to send it, so it replaces the clipboard even if it was the last text that crossed. */
@Serializable data class ClipboardPush(val text: String, val origin: String, val hash: String, val asked: Boolean? = null) {
    override fun toString() = "ClipboardPush(content hidden)"
}
@Serializable data class ClipboardResult(val status: String)
@Serializable data class ShareText(val text: String) { override fun toString() = "ShareText(content hidden)" }
@Serializable data class RingState(val ringing: Boolean)
/** [hash] is null when there is no picture to fetch. [colors] are `#RRGGBB`. */
@Serializable data class WallpaperState(val hash: String? = null, val colors: List<String> = emptyList())
@Serializable data class WallpaperGet(val hash: String)
@Serializable data class WallpaperData(val hash: String, val jpeg: String)
/** [resume]: the sender can go on from the middle. */
@Serializable data class FileOffer(val transferId: String, val name: String, val size: Long, val mimeType: String, val resume: Boolean? = null) {
    override fun toString() = "FileOffer($size bytes, name hidden)"
}
/** Also the payload of `file.retry`. [offset] is what the receiver has from an earlier attempt, and [sha256] its hash. */
@Serializable data class FileAccept(val transferId: String, val offset: Long? = null, val sha256: String? = null)
@Serializable data class FileStop(val transferId: String, val reason: String)
@Serializable data class FileComplete(val transferId: String, val sha256: String)
@Serializable data class FileResult(val transferId: String, val status: String)
@Serializable data class PhotosList(val limit: Int, val offset: Int)
@Serializable data class PhotoInfo(
    val id: String, val name: String, val takenAt: Long, val width: Int, val height: Int, val size: Long,
    val mimeType: String,
) {
    override fun toString() = "PhotoInfo($size bytes, name hidden)"
}
/** [access] is `all`, `limited` or `none`. */
@Serializable data class PhotosListResult(val access: String, val photos: List<PhotoInfo>)
@Serializable data class PhotosImage(val id: String, val maxPixels: Int)
@Serializable data class PhotosImageData(val id: String, val jpeg: String)
@Serializable data class PhotosGet(val id: String, val transferId: String)
/** [source] is `camera` or `screen`. */
@Serializable data class VideoOffer(val source: String)
/** [facing] is `back` or `front`, for the camera only. */
@Serializable data class VideoStart(val source: String, val facing: String? = null) {
    companion object { const val CAMERA = "camera"; const val SCREEN = "screen"; const val BACK = "back"; const val FRONT = "front"; val SOURCES = setOf(CAMERA, SCREEN) }
}
/** [reason] comes with [ENDED]. [control] is for the live screen: whether the Mac may tap and type on it. */
@Serializable data class VideoState(
    val source: String, val state: String, val reason: String? = null, val facing: String? = null, val control: Boolean? = null,
) {
    companion object {
        const val WAITING = "waiting"; const val LIVE = "live"; const val ENDED = "ended"
        const val DECLINED = "declined"; const val NO_PERMISSION = "no_permission"; const val NO_ANSWER = "no_answer"
        const val STOPPED = "stopped"; const val FAILED = "failed"
    }
}
@Serializable data class VideoAck(val frame: Int)
/** One finger. [x] and [y] go from 0 to 1 across the upright picture, from its top left. */
@Serializable data class VideoTouch(val phase: String, val x: Double, val y: Double) {
    companion object { const val DOWN = "down"; const val MOVE = "move"; const val UP = "up" }
}
@Serializable data class VideoType(val text: String) { override fun toString() = "VideoType(content hidden)" }
@Serializable data class VideoKey(val key: String) {
    companion object {
        const val BACK = "back"; const val HOME = "home"; const val RECENTS = "recents"
        const val ENTER = "enter"; const val TAB = "tab"; const val DELETE = "delete"; const val FORWARD_DELETE = "forward_delete"
        const val LEFT = "left"; const val RIGHT = "right"; const val UP = "up"; const val DOWN = "down"; const val SELECT_ALL = "select_all"
    }
}
@Serializable data class DeviceStatus(
    val batteryPercent: Int, val charging: Boolean, val pluggedIn: Boolean, val model: String, val osVersion: String,
    val network: String, val signalDbm: Int? = null, val storageFreeBytes: Long? = null, val storageTotalBytes: Long? = null,
    /** [mobile] is `on`, `airplane` or `none`. [mobileBars] is 0 to 4. */
    val bluetooth: Boolean? = null, val mobile: String? = null, val carrier: String? = null, val mobileBars: Int? = null,
    /** The screen is off, so the Mac should write less often. */
    val idle: Boolean? = null,
    /** What the Mac may not do, by [PhoneFeature]. */
    val blocked: List<String>? = null,
)
/** [mode] is `sound`, `vibrate` or `silent`. */
@Serializable data class SoundState(val mode: String, val doNotDisturb: Boolean, val canChange: Boolean)
@Serializable data class SoundSet(val mode: String? = null, val doNotDisturb: Boolean? = null)

object ErrorCode {
    const val NOT_PAIRED = "not_paired"
    const val INCOMPATIBLE_VERSION = "incompatible_version"
    const val UNSUPPORTED_TYPE = "unsupported_type"
    const val BAD_REQUEST = "bad_request"
    /** The person at the other device has turned this off. */
    const val NOT_ALLOWED = "not_allowed"
    const val BUSY = "busy"
}

@Serializable
data class Envelope(
    val v: Int, val id: String, val type: String, val re: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
) {
    /** Payloads can hold notification text, so they are never printed. */
    override fun toString() = "Envelope($type, id=$id)"

    /** Null when a newer peer sent a type this build does not know. */
    val knownType: MessageType? get() = MessageType.of(type)

    inline fun <reified T> body(): T = Protocol.json.decodeFromJsonElement(kotlinx.serialization.serializer<T>(), payload)

    companion object {
        inline fun <reified T> of(type: MessageType, payload: T, re: String? = null) = Envelope(
            Protocol.VERSION, UUID.randomUUID().toString(), type.wire, re,
            Protocol.json.encodeToJsonElement(payload).jsonObject,
        )
    }
}
