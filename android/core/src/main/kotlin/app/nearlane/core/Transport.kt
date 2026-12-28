package app.nearlane.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import kotlinx.coroutines.channels.Channel as Queue

/** The phone's long-lived key. On Android the private key stays inside the Android Keystore. */
class DeviceIdentity(val privateKey: PrivateKey, val certificate: X509Certificate) {
    val fingerprint = Fingerprint.of(certificate)
}

/** Accepts exactly one public key. Names, dates and issuers are irrelevant to a pinned self-signed key. */
private class PinnedTrustManager(private val pin: Fingerprint) : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("No certificate")
        if (Fingerprint.of(leaf) != pin) throw CertificateException("Key does not match the paired Mac")
    }
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = check(c)
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = check(c)
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = check(c)
    private fun never(): Nothing = throw CertificateException("Client only")
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = never()
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = never()
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = never()
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Always offers our one certificate, whatever issuers the server hints at. */
private class IdentityKeyManager(private val identity: DeviceIdentity) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = ALIAS
    override fun chooseEngineClientAlias(t: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = ALIAS
    override fun getClientAliases(t: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?) = arrayOf(identity.certificate)
    override fun getPrivateKey(alias: String?) = identity.privateKey
    override fun chooseServerAlias(t: String?, i: Array<out Principal>?, s: Socket?): String? = null
    override fun getServerAliases(t: String?, i: Array<out Principal>?): Array<String>? = null
    private companion object { const val ALIAS = "nearlane" }
}

/** A TLS 1.3 connection to one pinned Mac. */
class Channel private constructor(private val socket: SSLSocket, val endpoint: Endpoint) : Closeable {
    private val input = DataInputStream(socket.inputStream.buffered())
    private val output = socket.outputStream
    private val writeLock = Mutex()
    /** Agreed in the first exchange. Every message carries it from then on. */
    @Volatile var version = Protocol.VERSION

    suspend fun send(envelope: Envelope): Envelope = withContext(Dispatchers.IO) {
        writeLock.withLock { Framing.write(output, if (envelope.v == version) envelope else envelope.copy(v = version)) }
        envelope
    }

    suspend fun sendChunk(body: ByteArray, length: Int, kind: Int = Framing.BINARY) = withContext(Dispatchers.IO) {
        writeLock.withLock { Framing.writeChunk(output, body, length, kind) }
    }

    /** Blocks until a frame arrives. Close the channel to interrupt it. */
    suspend fun receiveFrame(timeoutMs: Int = Protocol.IDLE_TIMEOUT_MS): Frame = withContext(Dispatchers.IO) {
        socket.soTimeout = timeoutMs
        Framing.read(input)
    }

    /** For the handshake and pairing, where files have no place. */
    suspend fun receive(timeoutMs: Int = Protocol.IDLE_TIMEOUT_MS): Envelope =
        (receiveFrame(timeoutMs) as? Frame.Message)?.envelope ?: throw ProtocolException("Unexpected file chunk")

    override fun close() { runCatching { socket.close() } }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000

        /** Connects and handshakes. Throws if the server does not hold the pinned key. */
        suspend fun open(endpoint: Endpoint, pin: Fingerprint, identity: DeviceIdentity, newSocket: () -> Socket = ::Socket): Channel {
            val raw = newSocket()
            return closingOnCancel(raw) {
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
                raw.soTimeout = HANDSHAKE_TIMEOUT_MS
                val context = SSLContext.getInstance("TLSv1.3")
                context.init(arrayOf(IdentityKeyManager(identity)), arrayOf(PinnedTrustManager(pin)), null)
                val tls = context.socketFactory.createSocket(raw, endpoint.host, endpoint.port, true) as SSLSocket
                tls.enabledProtocols = arrayOf("TLSv1.3")
                tls.sslParameters = tls.sslParameters.apply { applicationProtocols = arrayOf(Protocol.ALPN) }
                tls.startHandshake()
                if (tls.applicationProtocol != Protocol.ALPN) throw ProtocolException("Not Nearlane")
                Channel(tls, endpoint)
            }
        }

        /** The first address that leads to the Mac, or why each of them did not. */
        class Race(val winner: Channel?, val failures: List<Exception>)

        /**
         * Tries the addresses in order without waiting long for any of them, because one that leads nowhere can take
         * seconds to say so. Only the holder of the pinned key can win.
         */
        suspend fun race(
            endpoints: List<Endpoint>, pin: Fingerprint, identity: DeviceIdentity, newSocket: () -> Socket = ::Socket, staggerMs: Long = STAGGER_MS,
        ): Race {
            var winner: Channel? = null
            try {
                return coroutineScope {
                    // Null means it is time for the next one.
                    val results = Queue<Result<Channel>?>(Queue.UNLIMITED)
                    val attempts = mutableListOf<Job>()
                    val failures = mutableListOf<Exception>()
                    val left = ArrayDeque(endpoints)
                    var running = 0
                    fun next() {
                        val endpoint = left.removeFirstOrNull() ?: return
                        running++
                        attempts += launch {
                            val result = try { Result.success(open(endpoint, pin, identity, newSocket)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
                            results.trySend(result)
                        }
                        if (left.isNotEmpty()) attempts += launch { delay(staggerMs); results.trySend(null) }
                    }
                    try {
                        next()
                        while (winner == null && running > 0) {
                            results.receive()?.fold({ winner = it }) { running--; failures += it as Exception }
                            if (winner == null) next()
                        }
                    } finally {
                        withContext(NonCancellable) {
                            attempts.forEach { it.cancel() }
                            attempts.joinAll()
                            results.close()
                            for (late in results) late?.getOrNull()?.close()
                        }
                    }
                    Race(winner, failures)
                }
            } catch (e: Throwable) { winner?.close(); throw e }
        }

        private const val STAGGER_MS = 400L

        /** Blocking socket calls ignore coroutine cancellation, so cancellation closes the socket under them. */
        private suspend fun <T> closingOnCancel(socket: Closeable, block: () -> T): T = coroutineScope {
            val work = async(Dispatchers.IO) { block() }
            try { work.await() } catch (e: Throwable) { runCatching { socket.close() }; throw e }
        }
    }
}

/** Runs [block] with a watcher that closes this channel as soon as the scope is cancelled or finishes. */
internal suspend fun <T> Channel.useCancellable(block: suspend CoroutineScope.() -> T): T = coroutineScope {
    val watcher = launch { try { awaitCancellation() } finally { close() } }
    try { block() } finally { watcher.cancel() }
}
