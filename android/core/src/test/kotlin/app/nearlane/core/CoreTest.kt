package app.nearlane.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File

class CoreTest {
    private fun json(name: String) =
        Protocol.json.parseToJsonElement(File(System.getProperty("protocolDir"), name).readText()).jsonObject

    @Test fun catalogueMatchesKotlinTypes() {
        val catalogue = json("messages.json")
        assertEquals(Protocol.VERSION, catalogue["protocolVersion"]!!.jsonPrimitive.int)
        val messages = catalogue["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(messages.map { it["type"]!!.jsonPrimitive.content }.toSet(), MessageType.entries.map { it.wire }.toSet())
        for (entry in messages) {
            val type = MessageType.of(entry["type"]!!.jsonPrimitive.content)!!
            assertEquals(type.wire, "implemented", entry["status"]!!.jsonPrimitive.content)
            val example = entry["example"] as JsonObject
            @Suppress("UNCHECKED_CAST") val serializer = type.serializer as KSerializer<Any>
            val decoded = Protocol.json.decodeFromJsonElement(serializer, example)
            assertEquals(type.wire, example, Protocol.json.encodeToJsonElement(serializer, decoded))
        }
    }

    @Test fun pairingVectors() {
        val v = json("pairing-vectors.json")
        fun text(key: String) = v[key]!!.jsonPrimitive.content
        fun bytes(key: String) = text(key).fromBase64Url()!!
        val mac = Fingerprint.parse(text("macFingerprint"))!!
        val secrets = PairingSecrets(bytes("secret"), mac, Fingerprint.parse(text("phoneFingerprint"))!!)
        assertArrayEquals(bytes("phoneProof"), secrets.phoneProof(bytes("phoneNonce")))
        assertArrayEquals(bytes("macProof"), secrets.macProof(bytes("phoneNonce"), bytes("macNonce")))
        assertEquals(text("code"), secrets.code(bytes("phoneNonce"), bytes("macNonce")))

        val payload = (PairingPayload.parse(text("qr")) as PairingPayload.Result.Ok).payload
        assertEquals(mac, payload.mac)
        assertArrayEquals(bytes("secret"), payload.secret)
        assertEquals(text("qrName"), payload.name)
        assertEquals(v["qrHosts"]!!.jsonArray.map { Endpoint(it.jsonPrimitive.content, 52345) }, payload.endpoints)
    }

    @Test fun badQrCodesAreRejected() {
        val good = json("pairing-vectors.json")["qr"]!!.jsonPrimitive.content
        val bad = listOf("", "https://example.com", "nearlane://pair?", good.replace("fp=", "fp=A"), good.replace("p=52345", "p=0"),
            good.replace("192.168.1.20,10.0.0.5", "evil.example"), good.replace("s=ZG", "s="), good.replace("n=Alex", "n=%zz"))
        bad.forEach { assertEquals(it, PairingPayload.Result.NotNearlane, PairingPayload.parse(it)) }
        assertEquals(PairingPayload.Result.NewerVersion, PairingPayload.parse(good.replace("v=1", "v=2")))
        assertEquals(PairingPayload.Result.NotLocal, PairingPayload.parse(good.replace("192.168.1.20,10.0.0.5", "203.0.113.5")))
        val mixed = PairingPayload.parse(good.replace("192.168.1.20,10.0.0.5", "203.0.113.5,172.32.0.1,172.31.0.1")) as PairingPayload.Result.Ok
        assertEquals("Only private addresses are ever used", listOf("172.31.0.1"), mixed.payload.endpoints.map { it.host })
    }

    @Test fun framesRoundTripAndBadOnesFail() {
        val out = ByteArrayOutputStream()
        val sent = Envelope.of(MessageType.ECHO, Echo("héllo", 5))
        Framing.write(out, sent)
        assertEquals(Frame.Message(sent), Framing.read(DataInputStream(ByteArrayInputStream(out.toByteArray()))))
        for (raw in listOf(byteArrayOf(-1, -1, -1, -1, 1), byteArrayOf(0, 0, 0, 0), byteArrayOf(0, 0, 0, 1, 9), byteArrayOf(0, 0, 0, 2, 1, '{'.code.toByte()))) {
            assertThrows(ProtocolException::class.java) { Framing.read(DataInputStream(ByteArrayInputStream(raw))) }
        }
    }

    @Test fun fileNamesAreMadeSafe() {
        mapOf(
            "report.pdf" to "report.pdf", "../../etc/passwd" to "passwd", "/abs/x.txt" to "x.txt", "C:\\dir\\y.txt" to "y.txt", "" to "File", ".." to "File",
            ".bashrc" to "bashrc", "a\u0000b\n.txt" to "ab.txt", "a:b.txt" to "ab.txt", "photo\u202Egpj.app" to "photogpj.app", "名前.png" to "名前.png",
        ).forEach { (raw, safe) -> assertEquals(safe, FileNames.safe(raw)) }
        val long = FileNames.safe("é".repeat(300) + ".jpeg")
        assertTrue(long, long.encodeToByteArray().size <= 200 && long.endsWith(".jpeg"))
    }

    @Test fun fileChunkLayoutMatchesTheProtocol() {
        val header = ByteArray(24).also { FileChunk.header(it, java.util.UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e"), 0x0102030405) }
        assertEquals("0f8fad5bd9cb469fa16570867728950e0000000102030405", header.joinToString("") { "%02x".format(it) })
    }

    @Test fun notificationContentStaysOutOfStrings() {
        val n = NotificationPosted("k", "Chat", "com.chat", "Alice", "SECRET", 1, false)
        val envelope = Envelope.of(MessageType.NOTIFICATION_POSTED, n)
        val broken = ByteArrayOutputStream().also { out ->
            val body = """{"v":1,"id":"x","type":"notification.posted","payload":"SECRET"}""".encodeToByteArray()
            java.io.DataOutputStream(out).run { writeInt(body.size + 1); write(Framing.JSON); write(body) }
        }
        val error = assertThrows(ProtocolException::class.java) { Framing.read(DataInputStream(ByteArrayInputStream(broken.toByteArray()))) }
        val names = "${FileOffer("i", "SECRET.pdf", 1, "x/y")} ${PhotosListResult("all", listOf(PhotoInfo("1", "SECRET.jpg", 1, 1, 1, 1, "x/y")))} " +
            "${Transfer(java.util.UUID.randomUUID(), true, "SECRET.txt", 1, "x/y")} ${VideoType("SECRET")} ${PairProof("SECRET", "SECRET")} " +
            "${ClipboardPush("SECRET", "o", "h")} ${ShareText("SECRET")} ${Hello(1, 1, "SECRET", "android", "1", Intent.PAIR)} ${HelloAck(1, "SECRET", "macos", "1")}"
        assertTrue(names, "SECRET" !in names)
        val qr = PairingPayload.parse(json("pairing-vectors.json")["qr"]!!.jsonPrimitive.content)
        assertTrue("$qr", "secret=" !in "$qr" && "192.168" !in "$qr")
        val printed = "$n $envelope ${NotificationAction("k", "0", "SECRET")} $error ${error.cause}"
        assertTrue(printed, "SECRET" !in printed && "Alice" !in printed)
    }

    @Test fun onlyWebLinksOpen() {
        mapOf(
            "https://example.com/a?b=1" to "https://example.com/a?b=1", "Look (HTTP://example.com/x)." to "HTTP://example.com/x",
            "see https://en.wikipedia.org/wiki/A_(b) now" to "https://en.wikipedia.org/wiki/A_(b)",
            "file:///etc/passwd" to null, "javascript:alert(1)" to null, "tel:123" to null, "https://" to null, "plain text" to null,
        ).forEach { (text, link) -> assertEquals(link, firstWebLink(text)) }
    }

    @Test fun unknownTypesDecode() {
        val message = Protocol.json.decodeFromString(Envelope.serializer(), """{"v":1,"id":"x","type":"future.thing","payload":{"a":1},"extra":true}""")
        assertNull(message.knownType)
        assertTrue("a" in message.payload)
    }
}
