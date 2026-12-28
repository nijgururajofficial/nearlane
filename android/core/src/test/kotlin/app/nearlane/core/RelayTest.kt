package app.nearlane.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** What the phone does with a Mac that asks for too much. Needs no Mac. */
class RelayTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = Files.createTempDirectory("relay").toFile()
    private val sent = LinkedBlockingQueue<Envelope>()
    private val outbox = object : Outbox {
        override val peer = Fingerprint("mac")
        override suspend fun invoke(message: Envelope) { sent.put(message) }
        override suspend fun chunk(body: ByteArray, length: Int, kind: Int) {}
    }
    @After fun end() { scope.cancel(); dir.deleteRecursively() }

    private fun SessionFeature.start() = also { scope.launch { session(outbox) } }
    private fun SessionFeature.tell(message: Envelope) = runBlocking { handle(message) }
    private fun next(type: MessageType): Envelope {
        while (true) (sent.poll(5, TimeUnit.SECONDS) ?: error("Nothing was sent")).let { if (it.knownType == type) return it }
    }
    private fun chunk(id: UUID, offset: Long, size: Int) = ByteArray(24 + size).also { FileChunk.header(it, id, offset) }

    @Test fun impossibleOffersAreRefused() {
        val asked = CopyOnWriteArrayList<Long>()
        val folder = FolderStore(dir)
        val store = object : FileStore {
            override fun create(name: String, size: Long, mimeType: String, reserved: Long): FileSink { asked += reserved; return folder.create(name, size, mimeType, reserved) }
        }
        val relay = FileRelay(store, FileTimeouts(stallMs = 400)).also { it.start() }
        fun offer(size: Long, id: UUID = UUID.randomUUID()) = relay.tell(Envelope.of(MessageType.FILE_OFFER, FileOffer("$id", "x.bin", size, "x/y")))!!
        fun reason(size: Long) = offer(size).body<FileStop>().reason
        assertEquals("too_large", reason(Long.MAX_VALUE))
        assertEquals("too_large", reason((1L shl 40) + 1))
        assertEquals("bad_request", reason(-1))
        val first = UUID.randomUUID()
        assertEquals(MessageType.FILE_ACCEPT, offer(1_000, first).knownType)
        runBlocking { relay.chunk(chunk(first, 0, 100)) }
        assertEquals(MessageType.FILE_ACCEPT, offer(50).knownType)
        assertEquals(MessageType.FILE_ACCEPT, offer(7).knownType)
        assertEquals("What the others still need counts as taken", listOf(0L, 900L, 950L), asked)
        assertEquals("busy", reason(1))
        repeat(3) { assertEquals("stalled", next(MessageType.FILE_CANCEL).body<FileStop>().reason) }
        assertEquals("Nothing is left behind", 0, dir.list()!!.size)
        assertEquals(MessageType.FILE_ACCEPT, offer(1).knownType)
    }

    @Test fun whatWasCancelledStaysCancelled() {
        val relay = FileRelay(FolderStore(dir)).also { it.start() }
        val id = UUID.randomUUID()
        fun offer() = relay.tell(Envelope.of(MessageType.FILE_OFFER, FileOffer("$id", "x.bin", 9, "x/y")))!!
        while (relay.send(BytesSource("probe", ByteArray(0))).let { relay.find(it)!!.state } == TransferState.FAILED) Thread.sleep(5)
        assertEquals(MessageType.FILE_ACCEPT, offer().knownType)
        relay.cancel(id)
        assertEquals("cancelled", offer().body<FileStop>().reason)
        relay.retry(id)
        assertEquals("$id", next(MessageType.FILE_RETRY).body<FileAccept>().transferId)
        assertEquals(MessageType.FILE_ACCEPT, offer().knownType)
    }

    private class SlowPhotos : PhotoLibrary {
        val gate = Semaphore(0)
        val made = LinkedBlockingQueue<String>()
        override fun list(offset: Int, limit: Int) = PhotosListResult("all", emptyList())
        override fun image(id: String, maxPixels: Int): ByteArray { made.put(id); gate.acquire(); return ByteArray(3) }
        override fun original(id: String): FileSource? = null
    }

    @Test fun photoRequestsAreLimitedAndNewestFirst() {
        val library = SlowPhotos()
        val relay = PhotoRelay(FileRelay(FolderStore(dir)), library).also { it.start() }
        fun ask(id: String) = relay.tell(Envelope.of(MessageType.PHOTOS_IMAGE, PhotosImage(id, 320)))
        // The session forgets earlier requests when it starts, so first make sure it has.
        while (library.made.poll(20, TimeUnit.MILLISECONDS) == null) ask("first")
        repeat(20) { if (library.made.size < 2) { ask("busy $it"); Thread.sleep(20) } }
        library.made.clear()
        val refused = (1..200).mapNotNull { ask("$it") }
        assertTrue("${refused.size}", refused.size in 130..140)
        assertTrue(refused.all { it.body<PhotosImageData>().jpeg.isEmpty() && it.re != null })
        // Asking again for one that is waiting makes one picture and answers both.
        assertEquals(null, ask("1"))
        assertEquals("Nothing more is made while all are busy", null, library.made.poll(50, TimeUnit.MILLISECONDS))
        library.gate.release()
        assertEquals("1", library.made.poll(5, TimeUnit.SECONDS))
        library.gate.release(500)
        val answers = generateSequence { sent.poll(300, TimeUnit.MILLISECONDS) }.filter { it.knownType == MessageType.PHOTOS_IMAGE_DATA }.map { it.body<PhotosImageData>() }.toList()
        assertEquals(2, answers.count { it.id == "1" })
        assertEquals(1, library.made.count { it == "2" })
    }
}
