package app.nearlane.core

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Drives the real Mac host with the real Android connection code. */
class InteropTest : WithMacHost() {
    @Test fun pairEchoAndReconnectAfterBothRestart() {
        var mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        mac.tell("echo")
        assertEquals("ok", mac.await("echo"))
        assertNotNull(runBlocking { phone.link.echo() })

        // Mac restarts while the phone keeps running.
        mac.kill()
        phone.await("dropped") { it.link !is Link.Connected }
        mac = MacHost()
        phone.awaitConnected()
        // Phone restarts while the Mac keeps running, then both.
        phone.kill()
        val second = Phone(phone.storage)
        second.awaitConnected()
        second.kill(); mac.kill()
        mac = MacHost()
        val third = Phone(phone.storage)
        third.awaitConnected()
        mac.await("devices 1 connected 1")
        assertNotNull(runBlocking { third.link.echo() })
    }

    @Test fun reconnectsWhenTheMacMoves() {
        val mac = MacHost()
        val phone = Phone()
        pair(mac, phone)
        phone.kill()
        // Every cached address is stale. Only a Bonjour result can help.
        val port = Regex(""""port":(\d+)""").find(phone.storage.text!!)!!.groupValues[1].toInt()
        val stale = MemoryStorage(phone.storage.text!!.replace("\"port\":$port", "\"port\":1"))
        val moved = Phone(stale)
        moved.await("waiting") { it.link is Link.Waiting }
        moved.link.onDiscovered("Nearlane-${moved.link.state.value.trust.mac!!.pin.serviceTag}", Endpoint("127.0.0.1", port))
        moved.awaitConnected()
    }

    private fun note(key: String, text: String, app: String = "com.chat") = NotificationPosted(
        key, "Chat", app, "Alice", text, System.currentTimeMillis(), false, null, listOf(NotificationActionInfo("0.r", "Reply", true)),
    )

    @Test fun notificationsReachTheMacAndComeBack() {
        val source = FakeSource()
        val mac = MacHost(); val phone = Phone(source = source)
        phone.relay.posted(note("before", "early"))
        pair(mac, phone)
        assertEquals("access=true active=before muted=", mac.await("state"))
        assertEquals("before early actions=0.r", mac.await("posted"))

        val start = System.nanoTime()
        phone.relay.posted(note("k1", "hi"))
        assertEquals("k1 hi actions=0.r", mac.await("posted"))
        assertTrue("Took too long", System.nanoTime() - start < 2_000_000_000)
        phone.relay.posted(note("k1", "hi")) // Unchanged, so not sent again.
        phone.relay.removed("before")
        assertEquals("before", mac.await("removed"))

        mac.tell("act k1 0.r on my way, 5 min")
        assertEquals("act k1 0.r on my way, 5 min", source.next())
        assertEquals("done", mac.await("result"))
        mac.tell("act k1 9.x"); assertEquals("gone", mac.await("result"))
        mac.tell("act nope 0.r x"); assertEquals("gone", mac.await("result"))
        mac.tell("dismiss k1"); assertEquals("dismiss k1", source.next())
        assertTrue(source.calls.isEmpty())

        mac.tell("icon ${ICON.sha()}"); assertEquals("${ICON.size}", mac.await("icon"))
        mac.tell("icon missing"); assertEquals("-1", mac.await("icon"))
        mac.tell("icon liar"); assertEquals("The hash must match", "-1", mac.await("icon"))
    }

    @Test fun mutedAppsNeverReachTheMac() {
        val source = FakeSource()
        val mac = MacHost(); val phone = Phone(source = source)
        pair(mac, phone)
        phone.relay.posted(note("noisy", "one", "com.noisy"))
        mac.await("posted noisy one")
        mac.tell("mute com.noisy")
        assertEquals("access=true active= muted=com.noisy", mac.await("state"))
        assertEquals(listOf(MutedApp("com.noisy", "Chat")), phone.relay.muted.value)
        phone.relay.posted(note("noisy", "two", "com.noisy"))
        phone.relay.posted(note("fine", "three"))
        // The next notification to arrive is the allowed one.
        assertEquals("fine three actions=0.r", mac.await("posted"))
        mac.tell("act noisy 0.r x"); assertEquals("gone", mac.await("result"))
        mac.tell("unmute com.noisy")
        assertEquals("two actions=0.r", mac.await("posted noisy"))
        phone.relay.setAccess(false)
        assertEquals("active= muted=", mac.await("state access=false"))
    }

    @Test fun choosingAppsFromTheMac() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.await("state")
        mac.tell("apps"); assertEquals("com.chat=Chat,com.noisy=Noisy", mac.await("apps"))
        phone.relay.posted(note("a", "one"))
        mac.await("posted a")
        mac.tell("only com.gone"); assertEquals("access=true active= muted=com.chat,com.noisy", mac.await("state"))
        assertEquals("Apps are named even when nothing of theirs is showing", listOf("Chat", "Noisy"), phone.relay.muted.value.map { it.app })
        phone.relay.setMuted("com.gone", "Gone", true)
        mac.tell("apps"); assertEquals("com.chat=Chat,com.noisy=Noisy,com.gone=Gone", mac.await("apps"))
        mac.tell("all"); assertEquals("one actions=0.r", mac.await("posted a"))
        assertEquals(emptyList<MutedApp>(), phone.relay.muted.value)
    }

    @Test fun soundIsShownAndChanged() {
        val mac = MacHost(); val phone = Phone()
        phone.tools.setSound(SoundState("silent", true, false))
        pair(mac, phone)
        assertEquals("silent true false", mac.await("sound"))
        phone.tools.setSound(SoundState("sound", false, true)); assertEquals("sound false true", mac.await("sound"))
        mac.tell("sound vibrate"); assertEquals("sound vibrate null", phone.next()); assertEquals("vibrate false true", mac.await("sounded"))
        mac.tell("sound quiet"); assertEquals("sound null true", phone.next()); assertEquals("sound true true", mac.await("sounded"))
    }

    @Test fun reconnectSendsOnlyWhatIsStillShowing() {
        var mac = MacHost(); val phone = Phone(source = FakeSource())
        pair(mac, phone)
        phone.relay.posted(note("a", "one")); phone.relay.posted(note("b", "two"))
        mac.await("posted b")
        mac.kill()
        phone.await("dropped") { it.link !is Link.Connected }
        phone.relay.removed("a"); phone.relay.posted(note("c", "three"))
        mac = MacHost()
        assertEquals("access=true active=b,c muted=", mac.await("state"))
    }

    @Test fun clipboardGoesBothWaysWithoutLooping() = runBlocking {
        val mac = MacHost(); val phone = Phone()
        assertEquals(SendResult.NOT_CONNECTED, phone.tools.sendClipboard("early", false))
        pair(mac, phone)
        mac.tell("clip from the mac")
        assertEquals("clip from the mac", phone.next())
        assertEquals("What just arrived is not sent back", SendResult.UNCHANGED, phone.tools.sendClipboard("from the mac", false))
        assertEquals(SendResult.SENT, phone.tools.sendClipboard("from the phone", false))
        assertEquals("from the phone", mac.await("clip"))
        mac.tell("clip from the phone")
        mac.tell("clip last")
        assertEquals("A clip the phone already has is not applied again", "clip last", phone.next())

        // The Mac handles these in order, so once the clip arrives, the pause is in effect.
        mac.tell("pause"); mac.tell("clip after pausing")
        assertEquals("clip after pausing", phone.next())
        assertEquals(SendResult.PAUSED, phone.tools.sendClipboard("while paused", false))
        mac.tell("resume")
        phone.tools.setClipboardPaused(true)
        assertEquals(SendResult.PAUSED, phone.tools.sendClipboard("quiet", false))
        mac.tell("clip ignored"); mac.tell("share seen")
        assertEquals("show seen", phone.next())
        assertEquals("Choosing to send works while paused", SendResult.SENT, phone.tools.sendClipboard("chosen", true))
        assertEquals("chosen", mac.await("clip"))
        assertEquals("Someone may choose to send the same thing twice", SendResult.SENT, phone.tools.sendClipboard("chosen", true))
        assertEquals("chosen", mac.await("clip"))
        assertEquals(SendResult.UNSUITABLE, phone.tools.sendClipboard("x".repeat(ClipboardGate.MAX_BYTES + 1), true))
        // Worst case for JSON escaping still fits in a frame.
        assertEquals(SendResult.SENT, phone.tools.share("\u0001".repeat(ClipboardGate.MAX_BYTES)))
    }

    @Test fun sharingStatusAndRing() = runBlocking {
        val mac = MacHost(); val phone = Phone()
        val status = DeviceStatus(50, false, false, "Test", "16", "wifi")
        phone.tools.setStatus(status)
        pair(mac, phone)
        assertEquals("50 false", mac.await("status"))
        phone.tools.setStatus(status.copy(charging = true, pluggedIn = true))
        assertEquals("50 true", mac.await("status"))
        assertEquals(SendResult.SENT, phone.tools.share("https://example.com/"))
        assertEquals("https://example.com/", mac.await("shared"))
        mac.tell("share https://example.com/2")
        assertEquals("show https://example.com/2", phone.next())
        assertEquals("true", mac.await("share"))
        mac.tell("ring"); assertEquals("ring true", phone.next()); assertEquals("true", mac.await("rang"))
        phone.tools.ringingChanged(false); assertEquals("false", mac.await("ringing"))
        mac.tell("hush"); assertEquals("ring false", phone.next()); assertEquals("false", mac.await("rang"))
    }

    @Test fun wallpapersGoBothWays() = runBlocking {
        val mac = MacHost()
        mac.tell("paper first picture")
        val phone = Phone()
        phone.wallpaper.share(null, listOf("#112233"))
        pair(mac, phone)
        suspend fun macPicture(test: (ByteArray?) -> Boolean) = withTimeout(5_000) { phone.wallpaper.mac.first(test) }
        assertEquals("first picture", macPicture { it != null }!!.decodeToString())
        assertEquals("- #112233", mac.await("wallpaper"))

        val large = ByteArray(WallpaperRelay.MAX_BYTES) { (it * 31).toByte() }
        phone.wallpaper.share(large, listOf("#112233"))
        assertEquals("${large.sha()} #112233", mac.await("wallpaper"))
        mac.tell("picture ${large.sha()}"); assertEquals("${large.size}", mac.await("picture"))
        mac.tell("picture ${ICON.sha()}"); assertEquals("An unknown picture is refused", "-1", mac.await("picture"))
        phone.wallpaper.share(large + 1, emptyList())
        assertEquals("A picture that is too large is not offered", "-", mac.await("wallpaper"))

        mac.tell("paper second picture")
        macPicture { it?.decodeToString() == "second picture" }
        mac.tell("paper none")
        assertNull(macPicture { it == null })
    }

    @Test fun unpairFromMacWhileConnected() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.tell("unpair")
        mac.await("devices 0")
        phone.await("forgotten") { it.trust.mac == null }
    }

    @Test fun unpairFromMacWhilePhoneIsOff() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        phone.kill()
        mac.await("devices 1 connected 0")
        mac.tell("unpair")
        mac.await("devices 0")
        Phone(phone.storage).await("forgotten") { it.trust.mac == null }
    }

    @Test fun unpairFromPhoneWhileConnected() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        phone.link.unpair()
        assertNull(phone.link.state.value.trust.mac)
        mac.await("devices 0")
        phone.await("delivered") { it.trust.owedUnpair.isEmpty() }
    }

    @Test fun unpairFromPhoneWhileMacIsOff() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.kill()
        phone.await("dropped") { it.link !is Link.Connected }
        phone.link.unpair()
        assertEquals(1, phone.link.state.value.trust.owedUnpair.size)
        // Survives a phone restart too.
        phone.kill()
        val restarted = Phone(phone.storage)
        MacHost().await("devices 0")
        restarted.await("delivered") { it.trust.owedUnpair.isEmpty() }
    }

    @Test fun cancellingOnEitherSideLeavesNoTrust() {
        val mac = MacHost(); val phone = Phone()
        phone.link.pair(mac.offer())
        phone.await("code") { it.pairing is Pairing.Verifying }
        phone.link.cancelPairing()
        assertTrue(mac.await("failed").contains("cancelled on the phone"))

        phone.await("reset") { it.pairing is Pairing.None }
        phone.link.pair(mac.offer())
        phone.await("code") { it.pairing is Pairing.Verifying }
        phone.link.confirmPairing()
        mac.tell("cancel")
        phone.await("declined") { it.pairing is Pairing.Failed }
        assertNull(phone.link.state.value.trust.mac)
    }

    @Test fun qrCodeWorksOnceOnly() {
        val mac = MacHost(); val phone = Phone(); val other = Phone(id = newIdentity("other"))
        val offer = mac.offer()
        phone.link.pair(offer)
        phone.await("code") { it.pairing is Pairing.Verifying }
        other.link.pair(offer)
        other.await("refused") { it.pairing is Pairing.Failed }
        phone.link.confirmPairing(); mac.tell("confirm")
        phone.awaitConnected()
    }

    @Test fun wrongSecretAndWrongKeyAreRefused() {
        val mac = MacHost(); val phone = Phone()
        val offer = mac.offer()
        phone.link.pair(PairingPayload(offer.mac, ByteArray(16), offer.name, offer.endpoints))
        phone.await("bad proof") { it.pairing is Pairing.Failed }

        val impostor = newIdentity("impostor").fingerprint
        assertThrows(IOException::class.java) { runBlocking { Channel.open(offer.endpoints.first(), impostor, identity) } }
        phone.link.dismissPairingError()
        phone.link.pair(PairingPayload(impostor, offer.secret, offer.name, offer.endpoints))
        val failed = phone.await("wrong key") { it.pairing is Pairing.Failed }.pairing as Pairing.Failed
        assertTrue(failed.reason, failed.reason.contains("does not match"))
    }

    @Test fun strangersAndUnbuiltFeaturesGetClearErrors() {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val saved = phone.link.state.value.trust.mac!!
        val endpoint = saved.endpoints.first().let { Endpoint(it.host, it.port) }
        val hello = Envelope.of(MessageType.HELLO, Hello(1, 1, "X", "android", "test", Intent.SESSION))
        runBlocking {
            Channel.open(endpoint, saved.pin, newIdentity("stranger")).use {
                it.send(hello)
                assertEquals(ErrorCode.NOT_PAIRED, it.receive(5_000).body<ErrorPayload>().code)
            }
            Channel.open(endpoint, saved.pin, identity).use {
                it.send(Envelope.of(MessageType.HELLO, Hello(7, 9, "X", "android", "test", Intent.SESSION)))
                assertEquals("incompatible_version", it.receive(5_000).body<ErrorPayload>().code)
            }
            phone.kill()
            Channel.open(endpoint, saved.pin, identity).use {
                it.send(hello)
                assertEquals(MessageType.HELLO_ACK, it.receive(5_000).knownType)
                it.send(Envelope.of(MessageType.PHOTOS_LIST, PhotosList(1, 0)))
                assertEquals(ErrorCode.UNSUPPORTED_TYPE, it.receive(5_000).body<ErrorPayload>().code)
            }
        }
    }

    /** Text that never arrived must not count as the last text sent. */
    @Test fun clipboardTextThatWasLostCanBeSentAgain() = runBlocking {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        mac.tell("pause"); mac.tell("clip now paused"); phone.next()
        assertEquals(SendResult.PAUSED, phone.tools.sendClipboard("lost", false))
        mac.tell("resume"); mac.tell("clip now on"); phone.next()
        assertEquals(SendResult.SENT, phone.tools.sendClipboard("lost", false))
        assertEquals("lost", mac.await("clip"))
        assertEquals(SendResult.UNCHANGED, phone.tools.sendClipboard("lost", false))
    }

    @Test fun clipboardTextFromElsewhereIsRefused() = runBlocking {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val saved = phone.link.state.value.trust.mac!!
        phone.kill()
        Channel.open(saved.endpoints.first().let { Endpoint(it.host, it.port) }, saved.pin, identity).use { raw ->
            suspend fun next(type: MessageType): Envelope { while (true) { val m = raw.receive(10_000); if (m.knownType == type) return m } }
            suspend fun push(text: String, origin: String): String {
                raw.send(Envelope.of(MessageType.CLIPBOARD_PUSH, ClipboardPush(text, origin, text.toByteArray().sha())))
                return next(MessageType.CLIPBOARD_RESULT).body<ClipboardResult>().status
            }
            raw.send(Envelope.of(MessageType.HELLO, Hello(1, 1, "X", "android", "test", Intent.SESSION)))
            next(MessageType.HELLO_ACK)
            val me = identity.fingerprint.value
            assertEquals("done", push("mine", me))
            assertEquals("refused", push("not mine", saved.fingerprint))
            assertEquals("refused", push("x".repeat(ClipboardGate.MAX_BYTES + 1), me))
            assertEquals("Too many at once", "refused", (1..25).map { push("flood $it", me) }.last())
        }
    }

    /** Anyone on the network can connect, so what comes before a session has to be cheap. */
    @Test fun floodsBeforeASessionAreCutOff() = runBlocking {
        val mac = MacHost(); val phone = Phone()
        pair(mac, phone)
        val saved = phone.link.state.value.trust.mac!!
        val endpoint = saved.endpoints.first().let { Endpoint(it.host, it.port) }
        val stranger = newIdentity("stranger")
        suspend fun flood(first: Envelope?, more: Envelope, count: Int) = Channel.open(endpoint, saved.pin, stranger).use { raw ->
            try { first?.let { raw.send(it) }; repeat(count) { raw.send(more) } } catch (_: java.io.IOException) {}
            // Whatever was answered, it ends with the Mac hanging up.
            try { while (true) raw.receive(10_000) } catch (e: java.net.SocketTimeoutException) { throw AssertionError("Still open", e) } catch (_: java.io.IOException) {}
        }
        flood(null, Envelope.of(MessageType.PING, Empty()), 20_000)
        flood(Envelope.of(MessageType.HELLO, Hello(1, 1, "X", "android", "test", Intent.SESSION)), Envelope.of(MessageType.PING, Empty()), 20_000)
        flood(null, Envelope.of(MessageType.ECHO, Echo("x".repeat(100_000), 1)), 1)
        assertTrue("The paired phone never noticed", (phone.link.echo() ?: 9_999) < 1_000)
    }
}
