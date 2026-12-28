package app.nearlane.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Sleep, frozen connections, missing networks, old versions, and what the debug logs say about them. */
class ReconnectTest : WithMacHost() {
    @Test fun reconnectsAfterTheMacSleeps() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        mac.tell("sleep")
        mac.await("slept")
        phone.awaitWaiting(Why.MAC_ASLEEP)
        // It keeps saying so, although the attempts since then were simply refused.
        Thread.sleep(1_000)
        assertEquals(Link.Waiting(Why.MAC_ASLEEP), phone.link.state.value.link)
        mac.tell("wake")
        phone.awaitConnected()
        assertNotNull(runBlocking { phone.link.echo() })
        mac.tell("bye")
        phone.awaitWaiting(Why.MAC_QUIT)
        MacHost()
        phone.awaitConnected()
    }

    /** Sharing from another app waits for the connection and sends at once, so connected has to mean ready. */
    @Test fun canSendTheMomentItIsConnected() {
        val mac = MacHost()
        var phone = Phone()
        pair(mac, phone)
        // The gap this guards against was short, so one attempt could miss it. Each round tries one feature first thing.
        repeat(30) { n ->
            phone.kill()
            phone = Phone(phone.storage)
            phone.awaitConnected()
            when (n % 3) {
                0 -> {
                    phone.files.send(BytesSource("now $n", ByteArray(10)))
                    val sent = phone.awaitTransfer("round $n") { !it.isRunning }
                    assertEquals("round $n: ${sent.problem}", TransferState.DONE, sent.state)
                }
                1 -> assertEquals("round $n", SendResult.SENT, runBlocking { phone.tools.sendClipboard("now $n", asked = true) })
                else -> assertTrue("round $n", phone.video.offer(VideoStart.CAMERA))
            }
        }
    }

    @Test fun noticesAConnectionThatOnlyLooksAlive() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        mac.freeze()
        Thread.sleep(5_500)
        assertTrue(phone.link.state.value.link is Link.Connected)
        phone.link.nudge()
        phone.await("noticed") { it.link !is Link.Connected }
        mac.thaw()
        phone.awaitConnected()
        // A live connection survives the same check.
        val since = phone.link.state.value.link
        Thread.sleep(5_500)
        phone.link.nudge()
        Thread.sleep(6_500)
        assertEquals(since, phone.link.state.value.link)
    }

    @Test fun waitsWithoutTryingWhileThereIsNoNetwork() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        phone.network.online = false
        phone.link.onNetworkChanged()
        phone.awaitWaiting(Why.NO_NETWORK)
        mac.await("devices 1 connected 0")
        phone.network.online = true
        phone.link.onNetworkChanged()
        phone.awaitConnected()
    }

    @Test fun tellsAnotherNetworkFromAClosedApp() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        mac.kill()
        phone.awaitWaiting(Why.NOT_RUNNING)
        phone.network.near = false
        phone.awaitWaiting(Why.OTHER_NETWORK)
        // A Mac that is found anyway still connects.
        MacHost()
        phone.awaitConnected()
    }

    @Test fun saysWhichSideToUpdate() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        phone.kill()
        val newer = Phone(phone.storage, versions = 2..3)
        newer.awaitWaiting(Why.UPDATE_MAC)
        newer.kill()
        mac.kill()
        val newMac = MacHost(version = 2)
        val older = Phone(phone.storage)
        older.awaitWaiting(Why.UPDATE_PHONE)
        assertTrue("the pairing survives", older.link.state.value.trust.mac != null)
        older.kill()
        newMac.kill()
        MacHost()
        Phone(phone.storage).awaitConnected()
    }

    /** Sends recognisable text through every feature, then looks for it in both logs. */
    @Test fun logsHoldNoContent() {
        val secret = "zebra-secret"
        val mac = MacHost()
        val phone = Phone(source = FakeSource())
        pair(mac, phone)
        phone.relay.posted(NotificationPosted("$secret-key", "$secret-app", "$secret.package", "$secret-title", "$secret-body", System.currentTimeMillis(), false, null, emptyList()))
        mac.await("posted $secret-key")
        mac.tell("clip $secret-clip")
        assertEquals("clip $secret-clip", phone.next())
        mac.tell("share $secret-share")
        assertEquals("show $secret-share", phone.next())
        val file = File(dir, "$secret.txt").apply { writeText("$secret-contents") }
        mac.tell("send ${file.path}")
        phone.awaitTransfer("file") { it.state == TransferState.DONE }
        mac.tell("sleep")
        phone.awaitWaiting(Why.MAC_ASLEEP)
        mac.tell("log")
        val macLog = mac.await("log ")
        val phoneLog = phone.log.export(emptyList())
        for ((side, log) in listOf("Mac" to macLog, "phone" to phoneLog)) {
            assertTrue("$side: $log", " connected" in log)
            for (private in listOf(secret, "Test Phone", "Test Mac", "127.0.0.1", phone.link.state.value.trust.mac!!.fingerprint, identity.fingerprint.value)) {
                assertTrue("$side logged $private: $log", private !in log)
            }
        }
    }

    /** A feature that throws something unexpected must not end the search for the Mac. */
    @Test fun carriesOnAfterAnythingUnexpected() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        phone.kill()
        val left = java.util.concurrent.atomic.AtomicInteger(2)
        val broken = object : SessionFeature {
            override val handles = emptySet<MessageType>()
            override suspend fun handle(message: Envelope): Envelope? = null
            override suspend fun session(send: Outbox) { if (left.getAndDecrement() > 0) throw IllegalStateException("private text") }
        }
        val again = Phone(phone.storage, extra = listOf(broken))
        again.await("connected after two failures") { it.link is Link.Connected && left.get() < 0 }
        assertTrue(runBlocking { again.link.echo() } != null)
        val log = again.log.export(emptyList())
        assertEquals(2, Regex("link_failed error=IllegalStateException").findAll(log).count())
        assertTrue("private text" !in log)
    }

    /** Old addresses that lead nowhere take seconds to fail, so the others must not wait for them. */
    @Test fun anAddressThatLeadsNowhereDoesNotHoldUpTheRest() = runBlocking {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        val saved = phone.link.state.value.trust.mac!!
        phone.kill()
        val real = saved.endpoints.first().let { Endpoint(it.host, it.port) }
        val nowhere = listOf(Endpoint("10.255.255.1", 9), Endpoint("10.255.255.2", 9))
        val start = System.nanoTime()
        val race = Channel.race(nowhere + real, saved.pin, identity, staggerMs = 200)
        val took = (System.nanoTime() - start) / 1_000_000
        assertEquals(real, race.winner?.endpoint)
        race.winner?.close()
        assertTrue("$took ms", took < 3_000)
        assertEquals("Nobody there", null, Channel.race(listOf(Endpoint("127.0.0.1", 1)), saved.pin, identity).winner)
        assertEquals("A key that isn't the Mac's never wins", null, Channel.race(listOf(real), Fingerprint(ByteArray(32).base64Url()), identity).winner)
    }

    @Test fun announcementsFromStrangersChangeNothing() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        val trusted = phone.link.state.value.trust.mac!!
        mac.kill()
        phone.awaitWaiting(Why.NOT_RUNNING)
        val name = "Nearlane-${trusted.pin.serviceTag}"
        // It never leaves the local network, whatever is announced.
        phone.link.onDiscovered(name, Endpoint("203.0.113.9", 443))
        repeat(200) { phone.link.onDiscovered("Nearlane-%016x".format(it), Endpoint("192.168.1.9", 1)) }
        repeat(50) { phone.link.onDiscovered(name, Endpoint("127.0.0.1", 1 + it)) }
        phone.link.onLost(name)
        MacHost()
        phone.awaitConnected()
        assertTrue(phone.link.state.value.trust.mac!!.endpoints.none { it.host == "203.0.113.9" })
    }
}
