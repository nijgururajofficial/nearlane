package app.nearlane.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import kotlinx.coroutines.channels.Channel as Queue

/** Shows each device's wallpaper on the other. See "Wallpaper" in PROTOCOL.md. */
class WallpaperRelay : SessionFeature {
    private var mine: WallpaperState? = null
    private var picture = ByteArray(0)
    private var outbox: Queue<Envelope>? = null
    private var wanted: String? = null
    private val _mac = MutableStateFlow<ByteArray?>(null)

    /** The Mac's wallpaper as a JPEG. Kept while disconnected, in memory only. */
    val mac: StateFlow<ByteArray?> = _mac.asStateFlow()

    /** What the Mac shows for this phone. [jpeg] may be null, leaving only [colors]. */
    @Synchronized fun share(jpeg: ByteArray?, colors: List<String>) {
        val usable = jpeg?.takeIf { it.size <= MAX_BYTES }
        val state = WallpaperState(usable?.let(::hash), colors.take(3))
        if (state == mine) return
        mine = state
        picture = usable ?: ByteArray(0)
        outbox?.trySend(Envelope.of(MessageType.WALLPAPER_STATE, state))
    }

    /** Forgets the Mac's picture, for example after unpairing. */
    @Synchronized fun clear() { wanted = null; _mac.value = null }

    override val handles = setOf(MessageType.WALLPAPER_STATE, MessageType.WALLPAPER_GET, MessageType.WALLPAPER_DATA)

    override suspend fun session(send: Outbox) {
        val queue = Queue<Envelope>(Queue.UNLIMITED)
        synchronized(this) { outbox = queue; mine?.let { queue.trySend(Envelope.of(MessageType.WALLPAPER_STATE, it)) } }
        try { for (message in queue) send(message) } finally { synchronized(this) { if (outbox === queue) outbox = null } }
    }

    @Synchronized private fun answer(message: Envelope): Envelope? = when (message.knownType) {
        MessageType.WALLPAPER_STATE -> {
            val new = message.body<WallpaperState>().hash
            when {
                new == null -> { clear(); null }
                _mac.value?.let(::hash) == new -> { wanted = new; null }
                else -> { wanted = new; Envelope.of(MessageType.WALLPAPER_GET, WallpaperGet(new)) }
            }
        }
        MessageType.WALLPAPER_GET -> {
            val asked = message.body<WallpaperGet>().hash
            Envelope.of(MessageType.WALLPAPER_DATA, WallpaperData(asked, if (asked == mine?.hash) picture.base64Url() else ""), message.id)
        }
        MessageType.WALLPAPER_DATA -> {
            val data = message.body<WallpaperData>()
            val jpeg = data.jpeg.fromBase64Url()
            if (jpeg != null && data.hash == wanted && hash(jpeg) == wanted) _mac.value = jpeg
            null
        }
        else -> null
    }

    override suspend fun handle(message: Envelope) = answer(message)

    companion object {
        const val MAX_BYTES = 600 * 1024
        private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).base64Url()
    }
}
