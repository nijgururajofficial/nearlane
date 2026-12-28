package app.nearlane.core

import app.nearlane.core.Fact.Companion.of
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlinx.coroutines.channels.Channel as Signal

@Serializable
data class SavedEndpoint(val host: String, val port: Int)

/** The Mac this phone trusts. [fingerprint] is the pin. */
@Serializable
data class TrustedMac(
    val fingerprint: String, val name: String, val endpoints: List<SavedEndpoint>, val pairedAt: Long,
) {
    val pin get() = Fingerprint(fingerprint)
}

/** [owedUnpair]: Macs we already forgot but have not been able to tell yet. */
@Serializable
data class Trust(val mac: TrustedMac? = null, val owedUnpair: List<TrustedMac> = emptyList())

/** Sends on the live connection. */
interface Outbox {
    /** The Mac's key, as proven when it connected. */
    val peer: Fingerprint
    suspend operator fun invoke(message: Envelope)
    /** Sends the first [length] bytes of [body] as a binary frame. Returns once the network stack has taken them. */
    suspend fun chunk(body: ByteArray, length: Int, kind: Int = Framing.BINARY)
}

/** What a feature does with the live connection. */
interface SessionFeature {
    /**
     * Runs for the length of one session and is cancelled when it ends. Must be ready to send by the first time it
     * suspends, because the link counts as connected from then on. Must not block before that.
     */
    suspend fun session(send: Outbox)
    /** Returns the reply, if any. Called only for types in [handles]. */
    suspend fun handle(message: Envelope): Envelope?
    val handles: Set<MessageType>
    /** A binary frame. The next frame is read once every feature has returned. */
    suspend fun chunk(body: ByteArray) {}
    /** This phone and the Mac are no longer paired. Comes before the session ends, if there is one. */
    fun forgotten() {}
}

/** Private app storage for one small text. Writes must be durable when they return. */
interface TextStorage {
    fun read(): String?
    fun write(text: String)
}

sealed interface Link {
    data object Idle : Link
    data object Connecting : Link
    /** Not connected. Retrying automatically. */
    data class Waiting(val why: Why) : Link
    data class Connected(val since: Long) : Link
}

/** Why there is no connection, as far as the phone can tell. */
enum class Why {
    /** The phone has no Wi-Fi or wired network. */
    NO_NETWORK,
    /** The Mac was last seen on another network and is not visible on this one. */
    OTHER_NETWORK,
    /** Same network, no answer. */
    NO_ANSWER,
    /** The Mac's address refuses connections, so it is on and Nearlane probably is not running. */
    NOT_RUNNING,
    /** The Mac said it was going to sleep. */
    MAC_ASLEEP,
    /** The Mac said Nearlane was quitting. */
    MAC_QUIT,
    /** A VPN or firewall on this phone forbids local connections. */
    BLOCKED,
    UPDATE_PHONE,
    UPDATE_MAC,
    /** The Mac answered and refused for another reason. */
    REFUSED,
}

/** What the phone knows about the network it is on. */
interface LocalLink {
    val online: Boolean
    /** Whether [host] is in this network's own address range. */
    fun reaches(host: String): Boolean
    data object Always : LocalLink { override val online = true; override fun reaches(host: String) = true }
}

sealed interface Pairing {
    data object None : Pairing
    data class Connecting(val macName: String) : Pairing
    data class Verifying(val code: String, val macName: String, val confirmedHere: Boolean) : Pairing
    data class Failed(val reason: String) : Pairing
}

data class LinkState(val trust: Trust, val link: Link = Link.Idle, val pairing: Pairing = Pairing.None)

private class PeerError(val code: String, message: String, val details: ErrorPayload? = null) : IOException(message)

/** Owns trust, pairing and the live connection. The Android service runs [run] for as long as it is alive. */
class LinkManager(
    private val scope: CoroutineScope,
    private val identity: DeviceIdentity,
    private val storage: TextStorage,
    private val deviceName: String,
    private val appVersion: String,
    /** Creates unconnected sockets. Android binds them to Wi-Fi so LAN traffic never goes out over mobile data. */
    private val newSocket: () -> Socket = ::Socket,
    private val features: List<SessionFeature> = emptyList(),
    /** The last step is only for a Mac that is probably somewhere else. */
    private val backoffMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000, 60_000, 120_000, 300_000, 900_000),
    private val network: LocalLink = LocalLink.Always,
    private val log: EventLog = EventLog(null),
    /** Waits between attempts. Android needs an alarm for this, because ordinary timers stop while the phone sleeps. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val versions: IntRange = Protocol.MIN_VERSION..Protocol.VERSION,
    private val permits: Permits? = null,
) {
    private val _state = MutableStateFlow(LinkState(load()))
    val state: StateFlow<LinkState> = _state.asStateFlow()

    /** Bonjour results by service tag. Anyone on the network can announce anything, so this never grows beyond [MAX_FOUND]. */
    private val discovered = LinkedHashMap<String, Endpoint>()
    /** Someone could pretend our Mac keeps moving, only to keep this phone busy. */
    private val moves = RateLimit(3, 10 * 60_000)
    private val wake = Signal<Unit>(Signal.CONFLATED)
    private val echoes = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var live: Channel? = null
    @Volatile private var pairing: Channel? = null
    private var pairJob: Job? = null
    /** Something changed that makes an attempt likely to work, so start over with short waits. */
    private val promising = AtomicBoolean()
    private val checking = AtomicBoolean()
    @Volatile private var lastAttempt = 0L
    @Volatile private var lastHeard = 0L
    /** What the Mac said when it last hung up. */
    @Volatile private var farewell: Why? = null
    /** The phone's screen is off. Both sides then keep in touch less often, because each message wakes the phone. */
    @Volatile var idle = false
    private var confirmed = CompletableDeferred<Unit>()
    /** After something unexpected. Doubles each time. */
    private val crashDelayMs = backoffMs.first() * 5

    private fun load(): Trust = storage.read()?.let {
        try { Protocol.json.decodeFromString(Trust.serializer(), it) } catch (_: IllegalArgumentException) { null }
    } ?: Trust()

    @Synchronized private fun saveTrust(change: (Trust) -> Trust) {
        val next = change(_state.value.trust)
        storage.write(Protocol.json.encodeToString(Trust.serializer(), next))
        _state.update { it.copy(trust = next) }
    }

    private fun setLink(link: Link) = _state.update { it.copy(link = link) }

    // Discovery and network hints

    fun onDiscovered(serviceName: String, endpoint: Endpoint) {
        if (!endpoint.isPrivate && !endpoint.isLoopback) return
        val tag = serviceName.removePrefix("Nearlane-").take(16)
        val trust = _state.value.trust
        val moved = synchronized(discovered) {
            val old = discovered.remove(tag)
            // Ours always has a place. Among the rest, the newest matter most, because one of them may be about to pair.
            val ours = (listOfNotNull(trust.mac) + trust.owedUnpair).map { it.pin.serviceTag }
            val others = discovered.keys.filter { it !in ours }
            if (tag !in ours && others.size >= MAX_FOUND) discovered.remove(others.first())
            discovered[tag] = endpoint
            old != endpoint
        }
        if (trust.mac?.pin?.serviceTag != tag) return
        // An address already known from last time is no news either.
        val known = !moved || trust.mac.endpoints.any { it.host == endpoint.host && it.port == endpoint.port }
        if (live == null) log.add(Event.MAC_FOUND, Key.STATE of (if (moved) Found.NEW_ADDRESS else Found.SAME_ADDRESS))
        when {
            moved && moves.allow() -> retryNow()
            known -> nudge()
            else -> nudge(60_000)
        }
    }

    /** It said goodbye or stopped answering, so its address means nothing any more. */
    fun onLost(serviceName: String) { synchronized(discovered) { discovered.remove(serviceName.removePrefix("Nearlane-").take(16)) } }

    private fun found(mac: Fingerprint): Endpoint? = synchronized(discovered) { discovered[mac.serviceTag] }

    private enum class Found { NEW_ADDRESS, SAME_ADDRESS }

    /** Tries at once and goes back to short waits. */
    fun retryNow() {
        promising.set(true)
        wake.trySend(Unit)
    }

    /**
     * A cheap moment to look: the screen came on, the app opened or a notification arrived. Tries to connect, or
     * makes sure a connection that looks alive still is. Timers cannot do that while the phone sleeps.
     * Does nothing within [gapMs] of the last attempt. Returns true if this started one.
     */
    fun nudge(gapMs: Long = 5_000): Boolean {
        val channel = live
        if (channel == null) {
            val due = network.online && System.nanoTime() - lastAttempt > gapMs * 1_000_000
            if (due) wake.trySend(Unit)
            return due
        }
        if (System.nanoTime() - lastHeard < 5_000_000_000 || !checking.compareAndSet(false, true)) return false
        scope.launch {
            val asked = System.nanoTime()
            // On a dead connection the write itself can block, so it must not hold up the check.
            val ping = launch { try { channel.send(Envelope.of(MessageType.PING, Empty())) } catch (_: IOException) { channel.close() } }
            delay(CHECK_MS)
            if (live === channel && lastHeard < asked) {
                log.add(Event.STALE)
                channel.close()
                retryNow()
            }
            ping.cancel()
            checking.set(false)
        }
        return false
    }

    /** The phone moved to another network, so the current socket is dead even if TCP has not noticed. */
    fun onNetworkChanged() {
        log.add(Event.NETWORK_CHANGED, Key.ONLINE of network.online)
        synchronized(discovered) { discovered.clear() }
        farewell = null
        live?.close()
        retryNow()
    }

    private fun candidates(mac: TrustedMac): List<Endpoint> =
        mac.endpoints.map { Endpoint(it.host, it.port) }.let { saved -> saved.take(1) + listOfNotNull(found(mac.pin)) + saved.drop(1) }.distinct()

    // Connection loop

    /** Goes on until it is cancelled. Nothing that goes wrong in one attempt may end it, because nobody would notice. */
    suspend fun run() {
        var crashes = 0
        while (true) {
            val started = System.nanoTime()
            try { keepConnected() } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // The class only. A message could quote anything.
                log.add(Event.LINK_FAILED, Key.ERROR of e)
            }
            live?.close()
            crashes = if (System.nanoTime() - started > 10 * 60_000_000_000) 1 else crashes + 1
            setLink(if (_state.value.trust.mac == null) Link.Idle else Link.Waiting(Why.NO_ANSWER))
            sleep((crashDelayMs shl (crashes - 1).coerceAtMost(6)).coerceAtMost(300_000))
        }
    }

    private suspend fun keepConnected() {
        var failures = 0
        try {
            while (true) {
                if (!network.online) {
                    // Nothing can work without a network, and Android says when one appears.
                    val trust = _state.value.trust
                    waitFor(if (trust.mac == null) null else Why.NO_NETWORK, failures, null)
                    wake.receive()
                    failures = 0
                    continue
                }
                lastAttempt = System.nanoTime()
                _state.value.trust.owedUnpair.forEach { deliverUnpair(it) }
                var why: Why? = null
                _state.value.trust.mac?.let { mac ->
                    // While waiting, keep saying why instead of flickering on every attempt.
                    if (_state.value.link !is Link.Waiting) setLink(Link.Connecting)
                    val result = connectOnce(mac)
                    if (result.established) failures = if (farewell == null) 0 else AFTER_FAREWELL
                    why = result.why
                }
                val trust = _state.value.trust
                if (trust.mac == null && trust.owedUnpair.isEmpty()) {
                    failures = 0
                    waitFor(null, 0, null)
                    wake.receive()
                } else {
                    val last = if (why in LIKELY_NEAR) backoffMs.lastIndex - 1 else backoffMs.lastIndex
                    val pause = backoffMs[failures.coerceAtMost(last)]
                    waitFor(if (trust.mac == null) null else why ?: Why.NO_ANSWER, failures, pause)
                    failures++
                    coroutineScope {
                        val timer = launch { sleep(pause); wake.trySend(Unit) }
                        wake.receive()
                        timer.cancel()
                    }
                }
                if (promising.getAndSet(false)) failures = 0
            }
        } finally {
            setLink(Link.Idle)
        }
    }

    /** Null when there is no Mac to wait for. */
    private fun waitFor(why: Why?, failures: Int, pause: Long?) {
        val next = if (why == null) Link.Idle else Link.Waiting(why)
        if (why != null && next != _state.value.link) {
            log.add(Event.WAITING, Key.WHY of why, Key.ATTEMPT of failures + 1, Key.RETRY_SECONDS of (pause ?: -1_000) / 1_000)
        }
        setLink(next)
    }

    private class Attempt(val established: Boolean, val why: Why?)

    /** Tries each known address until one leads to the Mac, then stays for as long as the connection lasts. */
    private suspend fun connectOnce(mac: TrustedMac): Attempt {
        val addresses = candidates(mac)
        var left = addresses
        var refused = false
        var blocked = false
        while (left.isNotEmpty()) {
            val race = Channel.race(left, mac.pin, identity, newSocket)
            for (failure in race.failures) {
                val text = failure.message.orEmpty()
                if ("refused" in text.lowercase()) refused = true
                if ("EPERM" in text || "EACCES" in text) blocked = true
            }
            val channel = race.winner ?: break
            val endpoint = channel.endpoint
            left = left - endpoint
            var established = false
            var since = 0L
            try {
                channel.useCancellable {
                    val ack = try { hello(channel, Intent.SESSION) } catch (e: PeerError) {
                        // Only the holder of the pinned key can say this, so it is safe to act on.
                        if (e.code == ErrorCode.NOT_PAIRED) { log.add(Event.UNPAIRED); forget(mac); return@useCancellable }
                        throw e
                    }
                    established = true
                    farewell = null
                    since = System.nanoTime()
                    lastHeard = since
                    remember(mac, ack, endpoint)
                    // The user may have unpaired while we were connecting.
                    if (_state.value.trust.mac?.fingerprint != mac.fingerprint) return@useCancellable
                    live = channel
                    val pinger = launch {
                        try {
                            while (true) {
                                delay(if (idle) Protocol.IDLE_PING_INTERVAL_MS else Protocol.PING_INTERVAL_MS)
                                channel.send(Envelope.of(MessageType.PING, Empty()))
                            }
                        } catch (_: IOException) { channel.close() }
                    }
                    val outbox = object : Outbox {
                        override val peer = mac.pin
                        override suspend fun invoke(message: Envelope) { channel.send(message) }
                        override suspend fun chunk(body: ByteArray, length: Int, kind: Int) = channel.sendChunk(body, length, kind)
                    }
                    // Undispatched, so every feature can send before anyone sees the link as connected or the Mac is heard.
                    val running = features.map { feature ->
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            try { feature.session(outbox) } catch (_: IOException) { channel.close() }
                        }
                    }
                    log.add(Event.CONNECTED)
                    setLink(Link.Connected(System.currentTimeMillis()))
                    try { serve(channel, mac) } finally { pinger.cancel(); running.forEach { it.cancel() } }
                }
            } catch (e: PeerError) {
                return Attempt(false, whyRefused(e))
            } catch (e: IOException) {
                if (established) log.add(Event.DISCONNECTED, Key.ERROR of e, Key.LASTED_SECONDS of (System.nanoTime() - since) / 1_000_000_000)
            } finally {
                live = null
                channel.close()
            }
            if (established || _state.value.trust.mac == null) return Attempt(established, farewell ?: Why.NO_ANSWER)
        }
        return Attempt(false, when {
            !network.online -> Why.NO_NETWORK
            farewell != null -> farewell
            blocked -> Why.BLOCKED
            addresses.none { network.reaches(it.host) } -> Why.OTHER_NETWORK
            refused -> Why.NOT_RUNNING
            else -> Why.NO_ANSWER
        })
    }

    private fun whyRefused(error: PeerError): Why {
        if (error.code != ErrorCode.INCOMPATIBLE_VERSION) return Why.REFUSED
        // Macs from before the versions were included can only be older than this phone.
        val newest = error.details?.maxVersion ?: return Why.UPDATE_MAC
        return if (newest < versions.first) Why.UPDATE_MAC else Why.UPDATE_PHONE
    }

    private suspend fun hello(channel: Channel, intent: Intent): HelloAck {
        channel.send(Envelope.of(MessageType.HELLO, Hello(versions.first, versions.last, deviceName, "android", appVersion, intent)))
        val ack = channel.expect(MessageType.HELLO_ACK).payloadOrFail<HelloAck>()
        if (ack.version !in versions) throw ProtocolException("Unexpected version")
        channel.version = ack.version
        return ack
    }

    private suspend fun Channel.expect(type: MessageType, timeoutMs: Int = 10_000): Envelope {
        val message = receive(timeoutMs)
        return when (message.knownType) {
            type -> message
            MessageType.ERROR -> message.payloadOrFail<ErrorPayload>().let { throw PeerError(it.code, it.message, it) }
            MessageType.PAIR_REJECT -> throw PeerError("declined", "Pairing was cancelled on the Mac.")
            else -> throw ProtocolException("Expected ${type.wire}, got ${message.type}")
        }
    }

    private inline fun <reified T> Envelope.payloadOrFail(): T =
        try { body<T>() } catch (_: IllegalArgumentException) { throw ProtocolException("Malformed $type") }

    private suspend fun serve(channel: Channel, mac: TrustedMac) {
        while (true) {
            val frame = channel.receiveFrame(if (idle) Protocol.IDLE_SILENCE_MS else Protocol.IDLE_TIMEOUT_MS)
            lastHeard = System.nanoTime()
            val message = when (frame) {
                is Frame.Message -> frame.envelope
                is Frame.Chunk -> { features.forEach { it.chunk(frame.body) }; continue }
            }
            if (message.v != channel.version) throw ProtocolException("Unexpected version")
            when (message.knownType) {
                MessageType.PING -> channel.send(Envelope.of(MessageType.PONG, Empty(), message.id))
                MessageType.ECHO -> channel.send(Envelope.of(MessageType.ECHO_REPLY, message.payloadOrFail<Echo>(), message.id))
                MessageType.ECHO_REPLY -> message.re?.let { echoes.remove(it)?.complete(Unit) }
                MessageType.UNPAIR -> {
                    forget(mac)
                    channel.send(Envelope.of(MessageType.UNPAIR_ACK, Empty(), message.id))
                    return
                }
                MessageType.BYE -> {
                    farewell = if (message.payloadOrFail<Bye>().reason == Bye.SLEEP) Why.MAC_ASLEEP else Why.MAC_QUIT
                    log.add(Event.DISCONNECTED, Key.WHY of farewell!!)
                    return
                }
                MessageType.PONG, MessageType.ERROR, MessageType.PAIR_CONFIRM -> Unit
                else -> {
                    val feature = features.firstOrNull { message.knownType in it.handles }
                    val reply = if (feature != null) {
                        try { permits?.refusal(message) ?: feature.handle(message) } catch (_: IllegalArgumentException) { throw ProtocolException("Malformed ${message.type}") }
                    } else {
                        Envelope.of(MessageType.ERROR,
                            ErrorPayload(ErrorCode.UNSUPPORTED_TYPE, "${message.type} is not supported by this version."), message.id)
                    }
                    reply?.let { channel.send(it) }
                }
            }
        }
    }

    private fun remember(mac: TrustedMac, ack: HelloAck, endpoint: Endpoint) = saveTrust { trust ->
        if (trust.mac?.fingerprint != mac.fingerprint) return@saveTrust trust
        val current = SavedEndpoint(endpoint.host, endpoint.port)
        val endpoints = (listOf(current) + mac.endpoints).distinctBy { it.host }.take(4)
        trust.copy(mac = mac.copy(name = cleanName(ack.name), endpoints = endpoints))
    }

    private fun forget(mac: TrustedMac) {
        saveTrust { trust -> if (trust.mac?.fingerprint == mac.fingerprint) trust.copy(mac = null) else trust }
        features.forEach { it.forgotten() }
    }

    // Unpairing

    /** Forgets the Mac now, then tells it. If it is unreachable the message is owed until it can be delivered. */
    fun unpair() {
        val mac = _state.value.trust.mac ?: return
        saveTrust { it.copy(mac = null, owedUnpair = it.owedUnpair.filter { o -> o.fingerprint != mac.fingerprint } + mac) }
        log.add(Event.UNPAIRED)
        features.forEach { it.forgotten() }
        live?.close()
        retryNow()
    }

    private suspend fun deliverUnpair(mac: TrustedMac) {
        val channel = Channel.race(candidates(mac), mac.pin, identity, newSocket).winner ?: return
        val delivered = try {
            channel.useCancellable {
                try {
                    hello(channel, Intent.SESSION)
                    channel.send(Envelope.of(MessageType.UNPAIR, Empty()))
                    // Whatever the Mac says first when a session begins comes before its answer.
                    withTimeoutOrNull(10_000) {
                        while (true) {
                            val message = channel.receive(10_000)
                            when (message.knownType) {
                                MessageType.UNPAIR_ACK -> break
                                MessageType.ERROR -> message.payloadOrFail<ErrorPayload>().let { throw PeerError(it.code, it.message, it) }
                                else -> Unit
                            }
                        }
                        true
                    } == true
                } catch (e: PeerError) { e.code == ErrorCode.NOT_PAIRED } finally { channel.close() }
            }
        } catch (_: IOException) { false }
        if (delivered) saveTrust { it.copy(owedUnpair = it.owedUnpair.filter { o -> o.fingerprint != mac.fingerprint }) }
    }

    // Pairing

    fun pair(payload: PairingPayload) {
        if (_state.value.trust.mac != null || pairJob?.isActive == true) return
        confirmed = CompletableDeferred()
        log.add(Event.PAIRING_STARTED, Key.ONLINE of network.online, Key.SAME_NETWORK of payload.endpoints.any { network.reaches(it.host) })
        _state.update { it.copy(pairing = Pairing.Connecting(payload.name)) }
        pairJob = scope.launch {
            val result = try {
                doPair(payload); Pairing.None
            } catch (e: CancellationException) {
                _state.update { it.copy(pairing = Pairing.None) }
                throw e
            } catch (e: PeerError) {
                log.add(Event.PAIRING_FAILED, Key.ERROR of e)
                Pairing.Failed(
                    if (e.code != ErrorCode.INCOMPATIBLE_VERSION) e.message ?: "The Mac refused to pair."
                    else if (whyRefused(e) == Why.UPDATE_MAC) "The Mac has an older Nearlane. Update it there, then try again."
                    else "This phone has an older Nearlane. Update it here, then try again.",
                )
            } catch (e: SSLException) {
                log.add(Event.PAIRING_FAILED, Key.ERROR of e)
                Pairing.Failed("That Mac's key does not match the QR code. Show a new code and try again.")
            } catch (e: IOException) {
                log.add(Event.PAIRING_FAILED, Key.ERROR of e)
                Pairing.Failed(when {
                    _state.value.pairing is Pairing.Verifying -> "The connection dropped before pairing finished."
                    !network.online -> "This phone isn't on Wi-Fi. Join the same network as ${payload.name}, then scan again."
                    payload.endpoints.none { network.reaches(it.host) } ->
                        "This phone and ${payload.name} are on different networks. Join the same Wi-Fi on both, then scan again."
                    else -> "Could not reach ${payload.name}. Both seem to be on the same network, but it may keep devices apart, as guest Wi-Fi " +
                        "often does. Also check that a VPN isn't blocking local connections."
                })
            } catch (e: Exception) {
                log.add(Event.PAIRING_FAILED, Key.ERROR of e)
                Pairing.Failed("Something went wrong on this phone. Show a new code on the Mac, then scan again.")
            }
            pairing = null
            _state.update { it.copy(pairing = result) }
            if (result == Pairing.None) { log.add(Event.PAIRED); retryNow() }
        }
    }

    /** The person at the phone says the codes match. */
    fun confirmPairing() { confirmed.complete(Unit) }

    fun cancelPairing() {
        val job = pairJob
        scope.launch {
            // Tell the Mac before cancellation closes the socket.
            withTimeoutOrNull(1_000) {
                try { pairing?.send(Envelope.of(MessageType.PAIR_REJECT, PairReject("declined"))) } catch (_: IOException) {}
            }
            job?.cancelAndJoin()
            _state.update { it.copy(pairing = Pairing.None) }
        }
    }

    private suspend fun doPair(payload: PairingPayload) {
        val race = Channel.race((payload.endpoints + listOfNotNull(found(payload.mac))).distinct(), payload.mac, identity, newSocket)
        // A wrong key says more than an address that didn't answer.
        val channel = race.winner ?: throw race.failures.firstOrNull { it is SSLException } ?: race.failures.lastOrNull() ?: IOException("No address")
        channel.useCancellable {
            hello(channel, Intent.PAIR)
            val secrets = PairingSecrets(payload.secret, payload.mac, identity.fingerprint)
            val phoneNonce = PairingSecrets.nonce()
            channel.send(Envelope.of(MessageType.PAIR_REQUEST, PairProof(phoneNonce.base64Url(), secrets.phoneProof(phoneNonce).base64Url())))
            val challenge = channel.expect(MessageType.PAIR_CHALLENGE).payloadOrFail<PairProof>()
            val macNonce = challenge.nonce.fromBase64Url()?.takeIf { it.size == 16 } ?: throw ProtocolException("Bad nonce")
            val proof = challenge.proof.fromBase64Url() ?: throw ProtocolException("Bad proof")
            if (!MessageDigest.isEqual(proof, secrets.macProof(phoneNonce, macNonce))) throw ProtocolException("Bad proof")

            val code = secrets.code(phoneNonce, macNonce)
            pairing = channel
            _state.update { it.copy(pairing = Pairing.Verifying(code, payload.name, false)) }
            val confirmer = launch {
                try {
                    confirmed.await()
                    _state.update { it.copy(pairing = Pairing.Verifying(code, payload.name, true)) }
                    channel.send(Envelope.of(MessageType.PAIR_CONFIRM, Empty()))
                } catch (_: IOException) { channel.close() }
            }
            // The Mac confirms only after both people have.
            channel.expect(MessageType.PAIR_CONFIRM, timeoutMs = 70_000)
            if (!confirmed.isCompleted) throw ProtocolException("Mac confirmed too early")
            confirmer.join()
            saveTrust { trust ->
                Trust(
                    TrustedMac(payload.mac.value, payload.name,
                        (listOf(channel.endpoint) + payload.endpoints).distinct().map { SavedEndpoint(it.host, it.port) },
                        System.currentTimeMillis()),
                    trust.owedUnpair.filter { it.fingerprint != payload.mac.value },
                )
            }
            channel.close()
        }
    }

    fun dismissPairingError() = _state.update { if (it.pairing is Pairing.Failed) it.copy(pairing = Pairing.None) else it }

    // Echo test

    /** Round-trips a message through the Mac. Returns milliseconds, or null without an answer in 5 seconds. */
    suspend fun echo(): Long? {
        val channel = live ?: return null
        val message = Envelope.of(MessageType.ECHO, Echo("hello from $deviceName", System.currentTimeMillis()))
        val reply = CompletableDeferred<Unit>()
        echoes[message.id] = reply
        val start = System.nanoTime()
        return try {
            channel.send(message)
            withTimeoutOrNull(5_000) { reply.await(); (System.nanoTime() - start) / 1_000_000 }
        } catch (_: IOException) { null } finally { echoes.remove(message.id) }
    }

    private companion object {
        const val CHECK_MS = 6_000L
        const val MAX_FOUND = 8
        /** A Mac that said goodbye will be away for a while, so skip the shortest waits. */
        const val AFTER_FAREWELL = 4
        val LIKELY_NEAR = setOf(Why.NO_ANSWER, Why.NOT_RUNNING, Why.MAC_ASLEEP, Why.MAC_QUIT)
    }
}
