package app.nearlane.core

import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

fun ByteArray.base64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
fun String.fromBase64Url(): ByteArray? = try { Base64.getUrlDecoder().decode(this) } catch (_: IllegalArgumentException) { null }

/** SHA-256 of a peer's DER SubjectPublicKeyInfo, base64url. This is the device identity everywhere. */
@JvmInline
value class Fingerprint(val value: String) {
    val bytes: ByteArray get() = value.fromBase64Url()!!
    /** Short public tag used in the Bonjour instance name. Not a trust decision. */
    val serviceTag: String get() = bytes.take(8).joinToString("") { "%02x".format(it) }
    /** Human-readable prefix for comparing devices by eye. */
    val display: String get() = bytes.take(16).chunked(4).joinToString(" ") { g -> g.joinToString("") { "%02X".format(it) } }

    companion object {
        fun of(cert: X509Certificate) =
            Fingerprint(MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).base64Url())
        fun parse(text: String) = text.fromBase64Url()?.takeIf { it.size == 32 }?.let { Fingerprint(it.base64Url()) }
    }
}

/** HMAC-SHA256 pairing maths, checked against `protocol/pairing-vectors.json`. */
class PairingSecrets(private val secret: ByteArray, private val mac: Fingerprint, private val phone: Fingerprint) {
    private fun hmac(label: String, vararg nonces: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret, "HmacSHA256"))
        update(label.encodeToByteArray()); update(0)
        update(mac.bytes); update(phone.bytes)
        nonces.forEach(::update)
        doFinal()
    }
    fun phoneProof(phoneNonce: ByteArray) = hmac("nearlane/1 phone", phoneNonce)
    fun macProof(phoneNonce: ByteArray, macNonce: ByteArray) = hmac("nearlane/1 mac", phoneNonce, macNonce)
    fun code(phoneNonce: ByteArray, macNonce: ByteArray): String {
        val h = hmac("nearlane/1 code", phoneNonce, macNonce)
        val n = h.take(4).fold(0L) { acc, b -> acc shl 8 or (b.toLong() and 0xff) }
        return "%06d".format(java.util.Locale.ROOT, n % 1_000_000)
    }
    companion object {
        fun nonce() = ByteArray(16).also { SecureRandom().nextBytes(it) }
    }
}

data class Endpoint(val host: String, val port: Int) {
    /** In a range that private networks use, so never an address on the internet. */
    val isPrivate: Boolean get() {
        val (a, b) = host.split('.').map { it.toIntOrNull() ?: -1 }.takeIf { it.size == 4 } ?: return false
        return a == 10 || a == 172 && b in 16..31 || a == 192 && b == 168 || a == 169 && b == 254
    }
    val isLoopback: Boolean get() = host.startsWith("127.")
}

/** Contents of the Mac's QR code: `nearlane://pair?v=1&fp=…&s=…&n=…&h=…&p=…` */
class PairingPayload(val mac: Fingerprint, val secret: ByteArray, val name: String, val endpoints: List<Endpoint>) {
    sealed interface Result {
        data class Ok(val payload: PairingPayload) : Result
        data object NotNearlane : Result
        data object NewerVersion : Result
        /** Its addresses are on the internet, not on a private network. */
        data object NotLocal : Result
    }

    companion object {
        private const val PREFIX = "nearlane://pair?"

        fun parse(text: String): Result {
            val trimmed = text.trim()
            if (!trimmed.startsWith(PREFIX) || trimmed.length > 2048) return Result.NotNearlane
            val q = try {
                trimmed.removePrefix(PREFIX).split('&').associate {
                    it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', "").replace("+", "%2B"), "UTF-8")
                }
            } catch (_: IllegalArgumentException) { return Result.NotNearlane }
            val version = q["v"]?.toIntOrNull() ?: return Result.NotNearlane
            if (version > Protocol.VERSION) return Result.NewerVersion
            val fp = q["fp"]?.let(Fingerprint::parse) ?: return Result.NotNearlane
            val secret = q["s"]?.fromBase64Url()?.takeIf { it.size == 16 } ?: return Result.NotNearlane
            val port = q["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return Result.NotNearlane
            // Literal addresses only, so a hostile QR cannot trigger DNS lookups.
            val given = q["h"].orEmpty().split(',').filter { it.matches(IPV4) }
            if (given.isEmpty()) return Result.NotNearlane
            val hosts = given.filter { Endpoint(it, port).isPrivate }.take(3)
            if (hosts.isEmpty()) return Result.NotLocal
            return Result.Ok(PairingPayload(fp, secret, cleanName(q["n"].orEmpty()), hosts.map { Endpoint(it, port) }))
        }

        private val IPV4 = Regex("""((25[0-5]|2[0-4]\d|1?\d?\d)(\.|$)){4}""")
    }
}

fun cleanName(raw: String): String =
    raw.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(64).ifEmpty { "Mac" }
