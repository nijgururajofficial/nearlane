package app.nearlane.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Files and photos in both directions. */
class FilesInteropTest : WithMacHost() {
    private fun randomFile(name: String, megabytes: Int) = File(dir, name).also { file ->
        val block = ByteArray(1 shl 20); val random = java.util.Random(7)
        file.outputStream().use { out -> repeat(megabytes) { random.nextBytes(block); out.write(block) } }
    }
    private fun File.sha() = java.security.DigestInputStream(inputStream(), java.security.MessageDigest.getInstance("SHA-256")).use { s ->
        val buffer = ByteArray(1 shl 16); while (s.read(buffer) >= 0) Unit; s.messageDigest.digest().base64Url()
    }
    private val macSaved get() = File(dir, "mac/saved")

    @Test fun hundredMegabytesEachWay() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val big = randomFile("big one.bin", 100)
        phone.files.send(FileOnDisk(big))
        val moving = phone.awaitTransfer("progress") { it.bytes in 1 until it.size && it.bytesPerSecond > 0 }
        assertEquals(TransferState.ACTIVE, moving.state)
        assertTrue(mac.await("progress").isNotEmpty())
        phone.awaitTransfer("sent") { it.state == TransferState.DONE }
        assertEquals("done ${big.length()}/${big.length()} big one.bin", mac.await("transfer in done").let { "done $it" })
        assertEquals(big.sha(), File(macSaved, "big one.bin").sha())

        mac.tell("send ${big.path}")
        val received = phone.awaitTransfer("received") { it.incoming && it.state == TransferState.DONE }
        assertEquals(big.sha(), File(received.location!!).sha())
        mac.await("transfer out done")
        // The connection stayed usable throughout.
        assertNotNull(runBlocking { phone.link.echo() })
    }

    @Test fun cancelAndRetryFromEitherSide() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val bytes = ByteArray(8_000_000) { (it / 3).toByte() }
        fun leftovers() = macSaved.list().orEmpty().toList() + phone.store.folder.list().orEmpty()

        // Phone sends. The phone cancels and retries, then the Mac does.
        phone.files.send(BytesSource("slow.bin", bytes, slow = true))
        val id = phone.awaitTransfer("moving") { it.bytes > 1_000_000 }.id
        phone.files.cancel(id)
        assertEquals(TransferState.CANCELLED, phone.files.find(id)!!.state)
        mac.await("transfer in cancelled")
        assertEquals("Nothing is left behind", emptyList<String>(), leftovers())
        phone.files.retry(id)
        phone.awaitTransfer("moving again") { it.state == TransferState.ACTIVE && it.bytes > 1_000_000 }
        mac.await("progress"); mac.tell("stop")
        phone.awaitTransfer("cancelled by the Mac") { it.state == TransferState.CANCELLED }
        mac.tell("again")
        phone.awaitTransfer("done") { it.state == TransferState.DONE }
        mac.await("transfer in done")
        assertEquals(bytes.sha(), File(macSaved, "slow.bin").sha())
        assertEquals(listOf("slow.bin"), leftovers())

        // Mac sends. The phone cancels and asks again.
        val file = File(dir, "from mac.bin").also { it.writeBytes(bytes) }
        phone.store.delayMs = 20
        mac.tell("send ${file.path}")
        val incoming = phone.awaitTransfer("arriving") { it.incoming && it.bytes > 1_000_000 }.id
        phone.files.cancel(incoming)
        mac.await("transfer out cancelled")
        phone.files.retry(incoming)
        val done = phone.awaitTransfer("arrived") { it.state == TransferState.DONE }
        assertEquals(bytes.sha(), File(done.location!!).sha())
        assertEquals("One entry for all attempts", 2, phone.files.transfers.value.size)
        assertEquals(setOf("slow.bin", "from mac.bin"), leftovers().toSet())
    }

    /** The amount already there when the phone's newest transfer starts moving again. */
    private fun Phone.resumedAt() = awaitTransfer("moving again") { it.state == TransferState.ACTIVE && it.bytes > 0 || it.state == TransferState.DONE }.bytes

    @Test fun droppedConnectionGoesOnByItself() {
        val mac = MacHost(); val phone = Phone()
        assertEquals(TransferProblem.DISCONNECTED, phone.files.send(BytesSource("early", ByteArray(1))).let { phone.files.find(it)!!.problem })
        pair(mac, phone)
        val bytes = java.util.Random(3).let { random -> ByteArray(12_000_000).also(random::nextBytes) }
        phone.files.send(BytesSource("drop.bin", bytes, slow = true))
        val waiting = phone.files.send(BytesSource("next.bin", ByteArray(5)))
        fun big() = phone.files.transfers.value.first { it.name == "drop.bin" }
        fun until(what: String, test: (Transfer) -> Boolean) = runBlocking {
            try { withTimeout(10_000) { phone.files.transfers.first { test(big()) } } } catch (e: Exception) { throw AssertionError("$what: ${big()}", e) }
        }
        until("moving") { it.bytes > 3_000_000 }
        // Away for a moment, because the Mac shows a new state only every 0.1 seconds and a quick return would hide this one.
        phone.network.online = false
        phone.link.onNetworkChanged()
        until("interrupted") { it.interrupted && it.problem == TransferProblem.DISCONNECTED }
        assertTrue("The one behind it waits too", phone.files.find(waiting)!!.interrupted)
        mac.await("transfer in failed(NearlaneCore.FileTransfer.Problem.disconnected)")
        phone.network.online = true
        phone.link.onNetworkChanged()
        until("moving again") { it.state == TransferState.ACTIVE && it.bytes > 0 }
        assertTrue("Did not begin again: ${big()}", big().bytes > 2_000_000)
        until("done") { it.state == TransferState.DONE }
        assertEquals(bytes.sha(), File(macSaved, "drop.bin").sha())
        phone.awaitTransfer("the next one") { it.id == waiting && it.state == TransferState.DONE }
        assertEquals(setOf("drop.bin", "next.bin"), macSaved.list().orEmpty().toSet())
    }

    @Test fun droppedConnectionGoesOnFromTheMacToo() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val file = randomFile("from mac.bin", 12)
        phone.store.delayMs = 25
        mac.tell("send ${file.path}")
        phone.awaitTransfer("arriving") { it.bytes > 3_000_000 }
        phone.link.onNetworkChanged()
        phone.awaitTransfer("interrupted") { it.interrupted }
        assertTrue("Did not begin again", phone.resumedAt() > 2_000_000)
        assertEquals(file.sha(), File(phone.awaitTransfer("done") { it.state == TransferState.DONE }.location!!).sha())
        assertEquals(1, phone.files.transfers.value.size)
        assertEquals(1, phone.store.folder.list()!!.size)
    }

    @Test fun aFileThatChangedMeanwhileBeginsAgain() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val file = randomFile("edited.bin", 8)
        phone.store.delayMs = 25
        mac.tell("send ${file.path}")
        phone.awaitTransfer("arriving") { it.bytes > 2_000_000 }
        phone.link.onNetworkChanged()
        phone.awaitTransfer("interrupted") { it.interrupted }
        java.io.RandomAccessFile(file, "rw").use { it.write("changed".toByteArray()) }
        assertEquals(file.sha(), File(phone.awaitTransfer("done") { it.state == TransferState.DONE }.location!!).sha())
    }

    @Test fun interruptedFilesCanBeCancelledAndAreForgottenInTime() {
        val mac = MacHost(times = "20,60,1"); val phone = Phone()
        pair(mac, phone)
        phone.files.send(BytesSource("gone.bin", ByteArray(12_000_000), slow = true))
        val id = phone.awaitTransfer("moving") { it.bytes > 1_000_000 }.id
        phone.network.online = false
        phone.link.onNetworkChanged()
        phone.awaitTransfer("interrupted") { it.interrupted }
        phone.files.cancel(id)
        assertEquals(TransferState.CANCELLED, phone.files.find(id)!!.state)
        assertTrue(!phone.files.find(id)!!.interrupted)
        Thread.sleep(1_500)
        assertEquals("The Mac keeps the beginning only for a while", emptyList<String>(), macSaved.list().orEmpty().toList())
    }

    /** The Mac asks for many at once and the phone sends one at a time, so the last ones wait much longer than one timeout. */
    @Test fun manyPhotosDoNotTimeOutWhileTheyWait() {
        val mac = MacHost(times = "1,60,600"); val phone = Phone()
        pair(mac, phone)
        phone.library.slow = true
        val ids = (11..16).map { "$it" }
        ids.forEach { phone.library.originals[it] = ByteArray(6_000_000) { i -> (i * 3).toByte() } }
        val start = System.nanoTime()
        ids.forEach { mac.tell("fetch $it") }
        assertEquals(ids.map { "IMG_$it.jpg" }.toSet(), ids.map { mac.await("fetched") }.toSet())
        assertTrue("Too fast to prove anything", System.nanoTime() - start > 2_000_000_000)
        phone.library.slow = false
        // One that never comes still ends.
        mac.tell("fetch 7"); assertEquals("IMG_7.jpg", mac.await("fetched"))
    }

    @Test fun awkwardFiles() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        fun send(source: FileSource) = phone.files.send(source).let { id -> phone.awaitTransfer(source.name) { it.id == id && !it.isRunning } }
        // Several at once, all with the same name: nothing is replaced.
        val same = (1..3).map { phone.files.send(BytesSource("same.txt", "copy $it".toByteArray())) }
        runBlocking { withTimeout(10_000) { phone.files.transfers.first { list -> same.all { id -> list.first { it.id == id }.state == TransferState.DONE } } } }
        assertEquals(listOf("copy 1", "copy 2", "copy 3"), listOf("same.txt", "same 2.txt", "same 3.txt").map { File(macSaved, it).readText() })

        assertEquals("An empty file is fine", TransferState.DONE, send(BytesSource("empty", ByteArray(0))).state)
        send(BytesSource("../../../escape.txt", ByteArray(1)))
        assertTrue(File(macSaved, "escape.txt").exists())
        assertEquals("Shrank while sending", TransferProblem.UNREADABLE, send(BytesSource("short", ByteArray(10), size = 500_000)).problem)
        assertTrue("short" !in macSaved.list()!!)

        phone.store.full = true
        mac.tell("send ${File(macSaved, "same.txt").path}")
        mac.await("transfer out failed(NearlaneCore.FileTransfer.Problem.noSpace)")
        phone.store.full = false
        mac.tell("again"); mac.await("transfer out done")
        mac.tell("send ${dir.path}"); mac.await("transfer out failed(NearlaneCore.FileTransfer.Problem.folder)")
        mac.tell("send ${dir.path}/nothing-here"); mac.await("transfer out failed(NearlaneCore.FileTransfer.Problem.unreadable)")
    }

    @Test fun damagedOrMalformedFilesAreNotKept() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val saved = phone.link.state.value.trust.mac!!
        val endpoint = saved.endpoints.first().let { Endpoint(it.host, it.port) }
        phone.kill()
        runBlocking {
            Channel.open(endpoint, saved.pin, identity).use { raw ->
                raw.send(Envelope.of(MessageType.HELLO, Hello(1, 1, "X", "android", "test", Intent.SESSION)))
                suspend fun next(type: MessageType): Envelope { while (true) { val m = raw.receive(10_000); if (m.knownType == type) return m } }
                next(MessageType.HELLO_ACK)
                suspend fun offer(size: Long): UUID = UUID.randomUUID().also {
                    raw.send(Envelope.of(MessageType.FILE_OFFER, FileOffer(it.toString(), "bad.bin", size, "x/y"))); next(MessageType.FILE_ACCEPT)
                }
                suspend fun chunk(id: UUID, offset: Long, size: Int) = ByteArray(24 + size).let { FileChunk.header(it, id, offset); raw.sendChunk(it, it.size) }

                val wrongSum = offer(5); chunk(wrongSum, 0, 5)
                raw.send(Envelope.of(MessageType.FILE_COMPLETE, FileComplete(wrongSum.toString(), ICON.sha())))
                assertEquals("checksum_mismatch", next(MessageType.FILE_RESULT).body<FileResult>().status)
                val early = offer(5); chunk(early, 0, 2)
                raw.send(Envelope.of(MessageType.FILE_COMPLETE, FileComplete(early.toString(), ByteArray(2).sha())))
                assertEquals("checksum_mismatch", next(MessageType.FILE_RESULT).body<FileResult>().status)
                val gap = offer(500); chunk(gap, 100, 5)
                assertEquals(gap.toString(), next(MessageType.FILE_CANCEL).body<FileStop>().transferId)
                val tooMuch = offer(5); chunk(tooMuch, 0, 6)
                assertEquals(tooMuch.toString(), next(MessageType.FILE_CANCEL).body<FileStop>().transferId)
                raw.send(Envelope.of(MessageType.FILE_OFFER, FileOffer("not-an-id", "x", 1, "x/y")))
                assertEquals("bad_request", next(MessageType.FILE_REJECT).body<FileStop>().reason)
                chunk(UUID.randomUUID(), 0, 5)
                raw.send(Envelope.of(MessageType.ECHO, Echo("still here", 1)))
                assertEquals("still here", next(MessageType.ECHO_REPLY).body<Echo>().text)
            }
        }
        assertEquals(emptyList<String>(), macSaved.list().orEmpty().toList())
    }

    @Test fun recentPhotos() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.tell("photos"); assertEquals("all 8,7", mac.await("photos"))
        mac.tell("thumb 7"); assertEquals("320", mac.await("thumb"))
        mac.tell("thumb 99"); assertEquals("-1", mac.await("thumb"))
        mac.tell("fetch 7"); assertEquals("IMG_7.jpg", mac.await("fetched"))
        mac.tell("fetch 7"); assertEquals("IMG_7 2.jpg", mac.await("fetched"))
        assertEquals(phone.library.originals["7"]!!.sha(), File(dir, "mac/photos/IMG_7 2.jpg").sha())
        phone.photos.changed()
        mac.await("photos changed")
    }

    /** A connection that says whatever a test wants, with the phone's key. */
    private fun raw(phone: Phone, block: suspend Raw.() -> Unit) {
        val saved = phone.link.state.value.trust.mac!!
        val endpoint = saved.endpoints.first().let { Endpoint(it.host, it.port) }
        phone.kill()
        runBlocking {
            Channel.open(endpoint, saved.pin, identity).use { channel ->
                channel.send(Envelope.of(MessageType.HELLO, Hello(1, 1, "X", "android", "test", Intent.SESSION)))
                Raw(channel).run { next(MessageType.HELLO_ACK); block() }
            }
        }
    }
    private class Raw(val channel: Channel) {
        suspend fun next(vararg types: MessageType): Envelope { while (true) { val m = channel.receive(10_000); if (m.knownType in types) return m } }
        suspend fun offer(id: UUID, size: Long, resume: Boolean? = null): Envelope {
            channel.send(Envelope.of(MessageType.FILE_OFFER, FileOffer(id.toString(), "raw.bin", size, "x/y", resume)))
            return next(MessageType.FILE_ACCEPT, MessageType.FILE_REJECT)
        }
        suspend fun refusal(id: UUID, size: Long) = offer(id, size).body<FileStop>().reason
        suspend fun chunk(id: UUID, offset: Long, size: Int) = ByteArray(24 + size).let { FileChunk.header(it, id, offset); channel.sendChunk(it, it.size) }
    }

    @Test fun impossibleOffersAreRefused() {
        val mac = MacHost(times = "20,1,600"); val phone = Phone()
        pair(mac, phone)
        raw(phone) {
            assertEquals("too_large", refusal(UUID.randomUUID(), Long.MAX_VALUE))
            assertEquals("too_large", refusal(UUID.randomUUID(), Long.MAX_VALUE - 50_000_000))
            assertEquals("bad_request", refusal(UUID.randomUUID(), -1))
            val free = dir.usableSpace
            val most = minOf(free / 2, 1L shl 40)
            val first = UUID.randomUUID()
            assertEquals(MessageType.FILE_ACCEPT, offer(first, most).knownType)
            if (most < 1L shl 40) assertEquals("Space promised to one file is not free for another", "no_space", refusal(UUID.randomUUID(), most))
            assertEquals(MessageType.FILE_ACCEPT, offer(UUID.randomUUID(), 10).knownType)
            assertEquals(MessageType.FILE_ACCEPT, offer(UUID.randomUUID(), 10).knownType)
            assertEquals("busy", refusal(UUID.randomUUID(), 10))
            // Nothing arrives for any of them, so all three make room again.
            repeat(3) { assertEquals("stalled", next(MessageType.FILE_CANCEL).body<FileStop>().reason) }
            assertEquals(MessageType.FILE_ACCEPT, offer(UUID.randomUUID(), 10).knownType)
        }
    }

    @Test fun whatWasCancelledStaysCancelled() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        raw(phone) {
            val id = UUID.randomUUID()
            assertEquals(MessageType.FILE_ACCEPT, offer(id, 1_000_000).knownType)
            chunk(id, 0, 1_000)
            mac.await("progress"); mac.tell("stop")
            next(MessageType.FILE_CANCEL)
            assertEquals("cancelled", refusal(id, 1_000_000))
            mac.tell("again")
            assertEquals(id.toString(), next(MessageType.FILE_RETRY).body<FileAccept>().transferId)
            assertEquals("Asked for here, so welcome again", MessageType.FILE_ACCEPT, offer(id, 1_000_000).knownType)
        }
    }

    @Test fun switchedOffFeaturesAreRefused() {
        val mac = MacHost(); val phone = Phone(source = FakeSource())
        phone.tools.setStatus(DeviceStatus(50, false, false, "Test", "16", "wifi"))
        pair(mac, phone)
        val file = randomFile("no.bin", 1)
        PhoneFeature.entries.forEach { phone.permits.set(it, false) }
        mac.tell("send ${file.path}"); mac.await("transfer out failed(NearlaneCore.FileTransfer.Problem.notAllowed)")
        mac.tell("ring"); assertEquals("nothing", mac.await("rang"))
        mac.tell("share hello"); assertEquals("false", mac.await("share"))
        mac.tell("sound silent"); assertEquals("nothing", mac.await("sounded"))
        mac.tell("act key 0"); assertEquals("not_allowed", mac.await("result"))
        mac.tell("thumb 7"); assertEquals("-1", mac.await("thumb"))
        assertEquals(null, phone.did.poll())
        // Looking at photos and copying them are separate choices.
        phone.permits.set(PhoneFeature.PHOTOS, true)
        mac.tell("thumb 7"); assertEquals("320", mac.await("thumb"))
        mac.tell("fetch 7"); assertEquals("nothing", mac.await("fetched"))
        phone.permits.set(PhoneFeature.PHOTO_ORIGINALS, true)
        mac.tell("fetch 7"); assertEquals("IMG_7.jpg", mac.await("fetched"))
        assertEquals(emptyList<String>(), phone.store.folder.list()!!.toList())
        // The clipboard has its own switch.
        mac.tell("clip still"); assertEquals("clip still", phone.next())
    }
}
