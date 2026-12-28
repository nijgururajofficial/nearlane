package app.nearlane.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel as Queue

/** Decides which clipboard changes cross the link. See "Clipboard" in PROTOCOL.md for how this stops loops. */
class ClipboardGate(private val origin: String) {
    private var last: String? = null

    /**
     * The message for text copied here, or null when the other side has it already or it should not be sent. [asked]
     * allows repeating the last one. Call [delivered] once it has arrived. Until then the same text can be sent again.
     */
    @Synchronized fun outgoing(text: String, asked: Boolean = false): ClipboardPush? {
        if (!fits(text)) return null
        val hash = hash(text)
        if (hash == last && !asked) return null
        return ClipboardPush(text, origin, hash, if (asked) true else null)
    }

    /** The other side has this now. */
    @Synchronized fun delivered(push: ClipboardPush) { last = push.hash }

    /** The text to put on this clipboard, or null when it is our own, already here, too long or damaged. */
    @Synchronized fun incoming(push: ClipboardPush): String? {
        if (push.origin == origin || push.hash == last && push.asked != true || !fits(push.text) || hash(push.text) != push.hash) return null
        last = push.hash
        return push.text
    }

    /** Text placed on this clipboard that the other side already has. */
    @Synchronized fun note(text: String) { last = hash(text) }

    companion object {
        const val MAX_BYTES = 128 * 1024
        fun fits(text: String) = text.isNotEmpty() && text.length <= MAX_BYTES && text.encodeToByteArray().size <= MAX_BYTES
        private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).base64Url()
    }
}

private val webLink = Regex("""\bhttps?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

/** The first web address in the text. Other schemes are never offered, because opening them can start apps. */
fun firstWebLink(text: String): String? {
    var link = webLink.find(text)?.value ?: return null
    while (link.last() in ".,;:!?'" || link.last() == ')' && '(' !in link) link = link.dropLast(1)
    return try { link.takeIf { !URI(it).host.isNullOrEmpty() } } catch (_: URISyntaxException) { null }
}

/** What the phone does when the Mac asks. Implemented by the Android app. */
interface PhoneActions {
    fun setClipboard(text: String)
    fun showReceived(text: String)
    /** Starts or stops ringing and returns whether it is ringing now. */
    fun ring(on: Boolean): Boolean
    /** Changes what is given and returns what is true afterwards. */
    suspend fun setSound(mode: String?, doNotDisturb: Boolean?): SoundState
}

/** Allows [count] things in any [perMs]. */
internal class RateLimit(private val count: Int, private val perMs: Long) {
    private val times = ArrayDeque<Long>()
    @Synchronized fun allow(now: Long = System.nanoTime() / 1_000_000): Boolean {
        while (times.isNotEmpty() && now - times.first() >= perMs) times.removeFirst()
        if (times.size >= count) return false
        times.addLast(now)
        return true
    }
}

enum class SendResult { SENT, PAUSED, NOT_CONNECTED, UNSUITABLE, UNCHANGED, REFUSED }

/** Clipboard, shared text, device status and ringing. Nothing is queued while disconnected. */
class ToolRelay(origin: String, private val storage: TextStorage, private val permits: Permits? = null) : SessionFeature {
    @Volatile var actions: PhoneActions? = null

    private val gate = ClipboardGate(origin)
    private val replies = ConcurrentHashMap<String, CompletableDeferred<Envelope?>>()
    private var outbox: Queue<Envelope>? = null
    @Volatile private var peer: Fingerprint? = null
    private val pushes = RateLimit(20, 10_000)
    private var status: DeviceStatus? = null
    private var sound: SoundState? = null
    private val _paused = MutableStateFlow(storage.read() == "paused")
    val clipboardPaused: StateFlow<Boolean> = _paused.asStateFlow()

    fun setClipboardPaused(paused: Boolean) {
        storage.write(if (paused) "paused" else "on")
        _paused.value = paused
    }

    /** [asked] means the person chose to send it, so it goes even when automatic syncing is paused here. */
    suspend fun sendClipboard(text: String, asked: Boolean): SendResult {
        if (!asked && _paused.value) return SendResult.PAUSED
        if (!ClipboardGate.fits(text)) return SendResult.UNSUITABLE
        if (synchronized(this) { outbox } == null) return SendResult.NOT_CONNECTED
        val push = gate.outgoing(text, asked) ?: return SendResult.UNCHANGED
        val reply = request(Envelope.of(MessageType.CLIPBOARD_PUSH, push))
        return when {
            reply?.knownType != MessageType.CLIPBOARD_RESULT -> SendResult.NOT_CONNECTED
            else -> when (reply.body<ClipboardResult>().status) {
                "done" -> { gate.delivered(push); SendResult.SENT }
                "paused" -> SendResult.PAUSED
                else -> SendResult.REFUSED
            }
        }
    }

    suspend fun share(text: String): SendResult {
        if (!ClipboardGate.fits(text)) return SendResult.UNSUITABLE
        val reply = request(Envelope.of(MessageType.SHARE_TEXT, ShareText(text)))
        return if (reply?.knownType == MessageType.SHARE_ACK) SendResult.SENT else SendResult.NOT_CONNECTED
    }

    /** Call when text from the Mac is copied here, so it is not sent back. */
    fun noteCopied(text: String) = gate.note(text)

    @Synchronized fun setStatus(new: DeviceStatus) {
        val full = new.copy(blocked = permits?.blocked?.value?.map { it.wire })
        if (full == status) return
        status = full
        outbox?.trySend(Envelope.of(MessageType.DEVICE_STATUS, full))
    }

    /** Tells the Mac, so it can say why something doesn't work. */
    @Synchronized fun permitsChanged() { status?.let(::setStatus) }

    @Synchronized fun setSound(new: SoundState) {
        if (new == sound) return
        sound = new
        outbox?.trySend(Envelope.of(MessageType.SOUND_STATE, new))
    }

    /** Ringing ended on the phone. */
    @Synchronized fun ringingChanged(on: Boolean) { outbox?.trySend(Envelope.of(MessageType.RING_STATE, RingState(on))) }

    private suspend fun request(message: Envelope): Envelope? {
        val reply = CompletableDeferred<Envelope?>()
        replies[message.id] = reply
        try {
            val sent = synchronized(this) { outbox?.trySend(message)?.isSuccess == true }
            return if (sent) withTimeoutOrNull(5_000) { reply.await() } else null
        } finally { replies.remove(message.id) }
    }

    override val handles = setOf(
        MessageType.CLIPBOARD_PUSH, MessageType.CLIPBOARD_RESULT, MessageType.SHARE_TEXT, MessageType.SHARE_ACK,
        MessageType.RING_START, MessageType.RING_STOP, MessageType.SOUND_SET,
    )

    override suspend fun session(send: Outbox) {
        val queue = Queue<Envelope>(Queue.UNLIMITED)
        peer = send.peer
        synchronized(this) {
            outbox = queue
            status?.let { queue.trySend(Envelope.of(MessageType.DEVICE_STATUS, it)) }
            sound?.let { queue.trySend(Envelope.of(MessageType.SOUND_STATE, it)) }
        }
        try { for (message in queue) send(message) } finally {
            synchronized(this) { if (outbox === queue) outbox = null }
            replies.values.forEach { it.complete(null) }
        }
    }

    override suspend fun handle(message: Envelope): Envelope? = when (message.knownType) {
        MessageType.CLIPBOARD_PUSH -> {
            val push = message.body<ClipboardPush>()
            // Macs only pass on what was copied on them, so the origin has to be the key they connected with.
            val status = when {
                !ClipboardGate.fits(push.text) || push.origin != peer?.value || !pushes.allow() -> "refused"
                _paused.value -> "paused"
                else -> { gate.incoming(push)?.let { actions?.setClipboard(it) }; "done" }
            }
            Envelope.of(MessageType.CLIPBOARD_RESULT, ClipboardResult(status), message.id)
        }
        MessageType.SHARE_TEXT -> {
            val text = message.body<ShareText>().text
            if (!ClipboardGate.fits(text)) Envelope.of(MessageType.ERROR, ErrorPayload(ErrorCode.BAD_REQUEST, "That text is too long."), message.id)
            else { actions?.showReceived(text); Envelope.of(MessageType.SHARE_ACK, Empty(), message.id) }
        }
        MessageType.RING_START, MessageType.RING_STOP ->
            Envelope.of(MessageType.RING_STATE, RingState(actions?.ring(message.knownType == MessageType.RING_START) == true), message.id)
        MessageType.SOUND_SET -> {
            val ask = message.body<SoundSet>()
            actions?.setSound(ask.mode, ask.doNotDisturb)?.let { Envelope.of(MessageType.SOUND_STATE, it, message.id) }
        }
        MessageType.CLIPBOARD_RESULT, MessageType.SHARE_ACK -> { message.re?.let { replies[it]?.complete(message) }; null }
        else -> null
    }
}
