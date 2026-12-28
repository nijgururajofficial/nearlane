package app.nearlane.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What someone can switch off for their Mac. Notifications, the clipboard and the camera have switches of their own. */
enum class PhoneFeature(val wire: String) {
    NOTIFICATION_ACTIONS("notification_actions"), FILES("files"), PHOTOS("photos"), PHOTO_ORIGINALS("photo_originals"),
    TEXT("text"), RING("ring"), SOUND("sound"),
}

/** The person's choices. Checked for every message from the Mac before any feature sees it, so a changed Mac app can't get around them. */
class Permits(private val storage: TextStorage) {
    private val _blocked = MutableStateFlow(load())
    val blocked: StateFlow<Set<PhoneFeature>> = _blocked.asStateFlow()

    private fun load() = storage.read().orEmpty().split(',').mapNotNull { wire -> PhoneFeature.entries.firstOrNull { it.wire == wire } }.toSet()

    @Synchronized fun set(feature: PhoneFeature, allowed: Boolean) {
        val next = if (allowed) _blocked.value - feature else _blocked.value + feature
        storage.write(next.joinToString(",") { it.wire })
        _blocked.value = next
    }

    private fun needs(type: MessageType?): Set<PhoneFeature> = when (type) {
        MessageType.NOTIFICATION_ACTION -> setOf(PhoneFeature.NOTIFICATION_ACTIONS)
        MessageType.FILE_OFFER -> setOf(PhoneFeature.FILES)
        MessageType.PHOTOS_LIST, MessageType.PHOTOS_IMAGE -> setOf(PhoneFeature.PHOTOS)
        MessageType.PHOTOS_GET -> setOf(PhoneFeature.PHOTOS, PhoneFeature.PHOTO_ORIGINALS)
        MessageType.SHARE_TEXT -> setOf(PhoneFeature.TEXT)
        MessageType.RING_START -> setOf(PhoneFeature.RING)
        MessageType.SOUND_SET -> setOf(PhoneFeature.SOUND)
        else -> emptySet()
    }

    /** What to answer when the person has switched this off, or null when it may go ahead. */
    fun refusal(message: Envelope): Envelope? {
        if (needs(message.knownType).none { it in _blocked.value }) return null
        return when (message.knownType) {
            MessageType.FILE_OFFER -> Envelope.of(MessageType.FILE_REJECT, FileStop(message.body<FileOffer>().transferId, ErrorCode.NOT_ALLOWED), message.id)
            MessageType.PHOTOS_GET -> Envelope.of(MessageType.FILE_CANCEL, FileStop(message.body<PhotosGet>().transferId, ErrorCode.NOT_ALLOWED))
            else -> Envelope.of(MessageType.ERROR, ErrorPayload(ErrorCode.NOT_ALLOWED, "Turned off on the phone."), message.id)
        }
    }
}
