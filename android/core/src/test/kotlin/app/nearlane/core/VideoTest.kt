package app.nearlane.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The relay on its own, with a Mac that answers only when told to. */
class VideoTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val sent = LinkedBlockingQueue<ByteArray>()
    private val asked = LinkedBlockingQueue<String>()
    private var clock = 0L
    private val relay = VideoRelay { clock }.also {
        it.source = object : VideoSource {
            override fun start(ask: VideoStart) = VideoState(ask.source, VideoState.WAITING)
            override fun stop() { asked.put("stop") }
            override fun keyframe() { asked.put("keyframe") }
            override fun setBitrate(share: Double) { asked.put("bitrate %.2f".format(java.util.Locale.ROOT, share)) }
            override fun touch(touch: VideoTouch) { asked.put("touch ${touch.phase}") }
            override fun type(text: String) { asked.put("type $text") }
            override fun press(key: String) { asked.put("press $key") }
        }
    }

    @After fun end() = scope.cancel()

    private fun watch() {
        scope.launch {
            relay.session(object : Outbox {
                override val peer = Fingerprint("test")
                override suspend fun invoke(message: Envelope) {}
                override suspend fun chunk(body: ByteArray, length: Int, kind: Int) { assertEquals(Framing.VIDEO, kind); sent.put(body.copyOf(length)) }
            })
        }
        while (!relay.offer("camera")) Thread.sleep(5)
        runBlocking { relay.handle(Envelope.of(MessageType.VIDEO_START, VideoStart("camera"))) }
        relay.setState(VideoState("camera", VideoState.LIVE))
    }
    private fun ack(frame: Int) = runBlocking { relay.handle(Envelope.of(MessageType.VIDEO_ACK, VideoAck(frame))) }
    private fun next() = ByteBuffer.wrap(sent.poll(5, TimeUnit.SECONDS) ?: error("Nothing was sent"))
    private fun number() = next().getInt(2)
    private fun nothingSent() = assertNull(sent.poll(150, TimeUnit.MILLISECONDS))

    @Test fun nothingLeavesUnlessTheMacAsked() {
        relay.frame(ByteArray(10), true, 0)
        watch()
        // Nothing can be decoded before the first keyframe.
        relay.frame(ByteArray(10), false, 0)
        nothingSent()
        relay.frame(ByteArray(10), true, 0)
        assertEquals(1, number())
        runBlocking { relay.handle(Envelope.of(MessageType.VIDEO_STOP, Empty())) }
        assertEquals("stop", asked.poll(5, TimeUnit.SECONDS))
        relay.frame(ByteArray(10), true, 0)
        nothingSent()
    }

    @Test fun largePicturesAreSplit() {
        watch()
        val picture = ByteArray(VideoRelay.MAX_PART + 5) { it.toByte() }
        relay.frame(picture, true, 5)
        val first = next(); val second = next()
        assertEquals(listOf<Byte>(3, 1), listOf(first.get(), first.get()))
        assertEquals(listOf<Byte>(1, 1), listOf(second.get(), second.get()))
        assertEquals(first.getInt(), second.getInt())
        val joined = ByteArray(first.remaining() + second.remaining())
        val firstSize = first.remaining(); first.get(joined, 0, firstSize); second.get(joined, firstSize, second.remaining())
        assertTrue(picture.contentEquals(joined))
    }

    @Test fun aSlowNetworkLosesPicturesInsteadOfTime() {
        watch()
        relay.frame(ByteArray(10), true, 0)
        repeat(100) { relay.frame(ByteArray(10), false, 0) }
        repeat(VideoRelay.MAX_WAITING) { assertEquals(it + 1, number()) }
        nothingSent()
        assertEquals("bitrate 0.60", asked.poll(5, TimeUnit.SECONDS))
        // Still too far behind, so not even a keyframe helps.
        relay.frame(ByteArray(10), true, 0)
        nothingSent()
        ack(24)
        assertEquals("keyframe", asked.poll(5, TimeUnit.SECONDS))
        relay.frame(ByteArray(10), false, 0)
        nothingSent()
        relay.frame(ByteArray(10), true, 0)
        assertEquals(25, number())
        // Quality comes back once things have been calm.
        clock += 6_000_000_000
        relay.frame(ByteArray(10), false, 0)
        assertEquals("bitrate 0.75", asked.poll(5, TimeUnit.SECONDS))
    }

    @Test fun theMacOperatesOnlyWhatItIsWatching() {
        fun tap() = runBlocking {
            relay.handle(Envelope.of(MessageType.VIDEO_TOUCH, VideoTouch(VideoTouch.DOWN, 0.5, 0.5)))
            relay.handle(Envelope.of(MessageType.VIDEO_TYPE, VideoType("hi")))
            relay.handle(Envelope.of(MessageType.VIDEO_KEY, VideoKey(VideoKey.HOME)))
        }
        tap()
        assertNull(asked.poll(100, TimeUnit.MILLISECONDS))
        watch()
        tap()
        assertEquals(listOf("touch down", "type hi", "press home"), List(3) { asked.poll(5, TimeUnit.SECONDS) })
        // Allowing it in the middle must not make the pictures wait for a keyframe.
        relay.frame(ByteArray(10), true, 0)
        relay.update(VideoState("screen", VideoState.LIVE, control = true))
        relay.frame(ByteArray(10), false, 0)
        assertEquals(listOf(1, 2), listOf(number(), number()))
        runBlocking { relay.handle(Envelope.of(MessageType.VIDEO_STOP, Empty())) }
        assertEquals("stop", asked.poll(5, TimeUnit.SECONDS))
        tap()
        assertNull(asked.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test fun acksThatMakeNoSenseAreIgnored() {
        watch()
        relay.frame(ByteArray(10), true, 0)
        ack(500); ack(-3)
        repeat(100) { relay.frame(ByteArray(10), false, 0) }
        repeat(VideoRelay.MAX_WAITING) { number() }
        nothingSent()
    }
}
