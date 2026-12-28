package app.nearlane.core

import java.nio.ByteBuffer
import kotlinx.coroutines.channels.Channel as Queue

/** Produces the picture. Implemented by the Android app. None of these may block. */
interface VideoSource {
    /** Asks the person holding the phone, then streams. Returns where that stands now. */
    fun start(ask: VideoStart): VideoState
    /** The Mac has seen enough, or the connection is gone. */
    fun stop()
    /** The next frame should be one that can be decoded by itself. */
    fun keyframe()
    /** [share] of the full bitrate, from [VideoRelay.LOWEST_SHARE] to 1. */
    fun setBitrate(share: Double)

    // The Mac operating the mirrored screen. Ignored unless that is what it is showing and the person allowed it.
    fun touch(touch: VideoTouch)
    fun type(text: String)
    fun press(key: String)
}

/** Sends the camera or the screen to the Mac, and drops frames rather than fall behind. See "Camera and screen" in PROTOCOL.md. */
class VideoRelay(private val now: () -> Long = System::nanoTime) : SessionFeature {
    @Volatile var source: VideoSource? = null

    private class Frame(val number: Int, val data: ByteArray, val keyframe: Boolean, val turns: Int)

    /** Holds envelopes and frames, in order. */
    private var outbox: Queue<Any>? = null
    /** The Mac asked for a stream and has not stopped it. */
    private var wanted = false
    private var made = 0
    private var acknowledged = 0
    /** Waiting for a keyframe to go on from. */
    private var skipping = true
    private var share = 1.0
    private var changedShare = 0L

    /** Tells the Mac someone wants to show it something. The Mac answers with `video.start`. False when not connected. */
    @Synchronized fun offer(source: String): Boolean = outbox?.trySend(Envelope.of(MessageType.VIDEO_OFFER, VideoOffer(source)))?.isSuccess == true

    @Synchronized fun setState(state: VideoState) {
        if (state.state == VideoState.LIVE) restart()
        if (wanted) outbox?.trySend(Envelope.of(MessageType.VIDEO_STATE, state))
        if (state.state == VideoState.ENDED) wanted = false
    }

    /** Something changed while it is live, such as [VideoState.control]. The pictures go on. */
    @Synchronized fun update(state: VideoState) { if (wanted) outbox?.trySend(Envelope.of(MessageType.VIDEO_STATE, state)) }

    private fun restart() {
        acknowledged = made
        skipping = true
        share = 1.0
        changedShare = now()
    }

    /** One encoded picture. [turns] is how many clockwise quarter turns show it upright. */
    @Synchronized fun frame(data: ByteArray, keyframe: Boolean, turns: Int) {
        val queue = outbox
        if (!wanted || queue == null) return
        val waiting = made - acknowledged
        if (waiting >= MAX_WAITING && !skipping) {
            skipping = true
            changeShare(share * 0.6)
        }
        if (skipping) {
            if (!keyframe || waiting > RESUME_WAITING) return
            skipping = false
        }
        if (share < 1 && now() - changedShare > RECOVER_NS) changeShare(share * 1.25)
        made++
        queue.trySend(Frame(made, data, keyframe, turns))
    }

    private fun changeShare(new: Double) {
        share = new.coerceIn(LOWEST_SHARE, 1.0)
        changedShare = now()
        source?.setBitrate(share)
    }

    @Synchronized private fun acknowledge(frame: Int) {
        if (frame !in acknowledged..made) return
        val before = made - acknowledged
        acknowledged = frame
        // Caught up enough to go on.
        if (skipping && before > RESUME_WAITING && made - frame <= RESUME_WAITING) source?.keyframe()
    }

    override val handles = setOf(MessageType.VIDEO_START, MessageType.VIDEO_STOP, MessageType.VIDEO_KEYFRAME, MessageType.VIDEO_ACK,
        MessageType.VIDEO_TOUCH, MessageType.VIDEO_TYPE, MessageType.VIDEO_KEY)

    override suspend fun session(send: Outbox) {
        val queue = Queue<Any>(Queue.UNLIMITED)
        synchronized(this) { outbox = queue; wanted = false }
        try {
            for (item in queue) if (item is Frame) write(item, send) else send(item as Envelope)
        } finally {
            synchronized(this) { if (outbox === queue) { outbox = null; wanted = false } }
            source?.stop()
        }
    }

    private suspend fun write(frame: Frame, send: Outbox) {
        var at = 0
        do {
            val length = minOf(MAX_PART, frame.data.size - at)
            val more = at + length < frame.data.size
            val flags = (if (frame.keyframe) KEYFRAME else 0) or (if (more) MORE else 0)
            val body = ByteBuffer.allocate(HEADER + length).put(flags.toByte()).put(frame.turns.mod(4).toByte()).putInt(frame.number)
                .put(frame.data, at, length).array()
            send.chunk(body, body.size, Framing.VIDEO)
            at += length
        } while (more)
    }

    override suspend fun handle(message: Envelope): Envelope? {
        when (message.knownType) {
            MessageType.VIDEO_START -> {
                val ask = message.body<VideoStart>()
                val source = source
                if (source == null || ask.source !in VideoStart.SOURCES) {
                    return Envelope.of(MessageType.VIDEO_STATE, VideoState(ask.source, VideoState.ENDED, VideoState.FAILED), message.id)
                }
                synchronized(this) { wanted = true }
                val state = source.start(ask)
                if (state.state == VideoState.ENDED) synchronized(this) { wanted = false }
                return Envelope.of(MessageType.VIDEO_STATE, state, message.id)
            }
            MessageType.VIDEO_STOP -> { synchronized(this) { wanted = false }; source?.stop() }
            MessageType.VIDEO_KEYFRAME -> source?.keyframe()
            MessageType.VIDEO_ACK -> acknowledge(message.body<VideoAck>().frame)
            MessageType.VIDEO_TOUCH -> { val touch = message.body<VideoTouch>(); if (watched()) source?.touch(touch) }
            MessageType.VIDEO_TYPE -> { val text = message.body<VideoType>().text; if (watched()) source?.type(text) }
            MessageType.VIDEO_KEY -> { val key = message.body<VideoKey>().key; if (watched()) source?.press(key) }
            else -> Unit
        }
        return null
    }

    @Synchronized private fun watched() = wanted

    companion object {
        const val KEYFRAME = 1
        const val MORE = 2
        const val HEADER = 6
        const val MAX_PART = 256 * 1024
        const val MAX_WAITING = 24
        const val RESUME_WAITING = 8
        const val LOWEST_SHARE = 0.15
        private const val RECOVER_NS = 5_000_000_000
    }
}
