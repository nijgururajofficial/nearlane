package app.nearlane.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel as Queue

enum class TransferState { WAITING, ACTIVE, DONE, CANCELLED, FAILED }

enum class TransferProblem(val wire: String) {
    DISCONNECTED("disconnected"), NO_SPACE("no_space"), CHECKSUM("checksum_mismatch"), SAVE_FAILED("save_failed"),
    UNREADABLE("unreadable"), GONE("gone"), BUSY("busy"), STALLED("stalled"), TOO_LARGE("too_large"), NOT_ALLOWED("not_allowed");

    companion object { fun of(wire: String?) = entries.firstOrNull { it.wire == wire } ?: SAVE_FAILED }
}

data class Transfer(
    val id: UUID, val incoming: Boolean, val name: String, val size: Long, val mimeType: String,
    val state: TransferState = TransferState.WAITING, val problem: TransferProblem? = null,
    val bytes: Long = 0, val bytesPerSecond: Long = 0,
    /** Where a received file is, in the form the [FileStore] uses. */
    val location: String? = null,
    val started: Long = System.currentTimeMillis(),
    /** The connection dropped, and it goes on by itself when both are back. */
    val interrupted: Boolean = false,
) {
    override fun toString() = "Transfer(${if (incoming) "in" else "out"}, $state, $problem, $bytes of $size${if (interrupted) ", interrupted" else ""}, name hidden)"
    val isRunning get() = state == TransferState.WAITING || state == TransferState.ACTIVE
    val canRetry get() = !isRunning && state != TransferState.DONE
    val fraction get() = if (state == TransferState.DONE) 1f else if (size > 0) (bytes.toDouble() / size).toFloat() else 0f
}

/** Something to send. It must stay readable from the start until [close], so a failed transfer can be retried. */
interface FileSource {
    val name: String
    val size: Long
    val mimeType: String
    fun open(): InputStream
    fun close() {}
}

class NoSpaceException : IOException("No space")

interface FileStore {
    /**
     * Prepares a hidden or temporary file. Throws [NoSpaceException] when it won't fit next to the [reserved] bytes that
     * other files on their way still need. Neither number is ever large enough to overflow when added up.
     */
    fun create(name: String, size: Long, mimeType: String, reserved: Long): FileSink
}

interface FileSink {
    fun write(bytes: ByteArray, offset: Int, length: Int)
    /** Throws away what has been written, to begin again. */
    fun restart()
    /** Makes the finished file visible under a name nothing else uses. */
    fun commit(): Saved
    fun abort()
    data class Saved(val name: String, val location: String)
}

object FileNames {
    /** A plain file name from whatever another device suggested. */
    fun safe(raw: String): String {
        val name = raw.split('/', '\\').lastOrNull { it.isNotEmpty() }.orEmpty()
            .filter { it.category != CharCategory.CONTROL && it !in "\u200e\u200f\u061c" && it !in '\u202a'..'\u202e' && it !in '\u2066'..'\u2069' && it != ':' }
            .trim().trimStart('.')
        if (name.isEmpty()) return "File"
        if (name.encodeToByteArray().size <= 200) return name
        val ext = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.encodeToByteArray().size <= 20 }
        var stem = name.substringBeforeLast('.')
        while (stem.encodeToByteArray().size > 175) stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
        return if (ext != null) "$stem.$ext" else stem
    }
}

/** Body of a binary frame: 16 bytes of transfer ID, 8 bytes of offset, data. */
internal object FileChunk {
    const val HEADER = 24
    const val MAX_DATA = 256 * 1024
    fun header(into: ByteArray, id: UUID, offset: Long) {
        ByteBuffer.wrap(into).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putLong(offset)
    }
}

/** Bytes per second over the last three seconds. */
internal class SpeedMeter {
    private val samples = ArrayDeque<Pair<Long, Long>>()
    fun add(bytes: Long, now: Long = System.nanoTime() / 1_000_000): Long {
        if (samples.size > 1 && now - samples.last().first < 100) samples.removeLast()
        samples.addLast(now to bytes)
        while (samples.size > 2 && now - samples.first().first > 3_000) samples.removeFirst()
        val span = now - samples.first().first
        return if (span > 50) (bytes - samples.first().second) * 1_000 / span else 0
    }
}

/** Tests use shorter ones. */
data class FileTimeouts(
    /** For the Mac to offer something again, while nothing else arrives from it. */
    val askMs: Long = 20_000,
    /** Without any data in the middle of a file. */
    val stallMs: Long = 60_000,
    /** What a dropped connection left unfinished is kept this long. */
    val keepMs: Long = 30 * 60_000,
)

/** Sends and receives files. See "Files" in PROTOCOL.md. */
class FileRelay(
    private val store: FileStore, private val timeouts: FileTimeouts = FileTimeouts(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SessionFeature {
    /** The beginning of a file whose connection dropped. */
    private class Kept(val sink: FileSink, val hash: MessageDigest, val received: Long)

    private class Record(val source: FileSource?) {
        /** Changes whenever a transfer starts or stops, so work for an earlier attempt can tell it is stale. */
        @Volatile var attempt = 0
        var answer: CompletableDeferred<Envelope?>? = null
        var sink: FileSink? = null
        var hash: MessageDigest = MessageDigest.getInstance("SHA-256")
        var speed = SpeedMeter()
        var lastShown = 0L
        var received = 0L
        var kept: Kept? = null
        /** The Mac says it can go on from the middle. */
        var resumable = false
        /** The Mac may still find that its file has changed, and begin again. */
        var mayRestart = false
        /** When it began waiting, or data last arrived. */
        var since = 0L
        var allowance = 0L
        /** Cancelled on this phone, so only this phone can bring it back. */
        var cancelledHere = false
        /** How far it ever got, and how many times in a row it got no further. */
        var best = 0L
        var stuck = 0
    }

    private val records = ConcurrentHashMap<UUID, Record>()
    private val _transfers = MutableStateFlow(emptyList<Transfer>())
    /** Newest first. In memory only. */
    val transfers: StateFlow<List<Transfer>> = _transfers.asStateFlow()

    /** Control messages leave in order, so a cancel can never overtake the offer that follows it. */
    private var outbox: Queue<Envelope>? = null
    private val wake = Queue<Unit>(Queue.CONFLATED)
    /** When data last arrived for any file. */
    private var lastData = 0L
    private var unpaired = false

    private fun now() = System.nanoTime() / 1_000_000

    fun find(id: UUID): Transfer? = _transfers.value.firstOrNull { it.id == id }

    private fun change(id: UUID, edit: (Transfer) -> Transfer) = _transfers.update { list -> list.map { if (it.id == id) edit(it) else it } }

    private inline fun <reified T> post(type: MessageType, payload: T, re: String? = null): Envelope? {
        val message = Envelope.of(type, payload, re)
        return message.takeIf { outbox?.trySend(it)?.isSuccess == true }
    }

    // Control

    /** Queues a file. Takes over [source] and closes it when it is no longer needed. */
    fun send(source: FileSource, id: UUID = UUID.randomUUID()): UUID {
        synchronized(this) {
            records.put(id, Record(source))?.source?.close()
            _transfers.update { list -> listOf(Transfer(id, false, FileNames.safe(source.name), source.size, source.mimeType)) + list.filter { it.id != id } }
            trim()
            if (outbox == null) finish(id, TransferState.FAILED, TransferProblem.DISCONNECTED)
        }
        wake.trySend(Unit)
        return id
    }

    @Synchronized fun cancel(id: UUID) {
        if (find(id)?.let { it.isRunning || it.interrupted } != true) return
        post(MessageType.FILE_CANCEL, FileStop(id.toString(), "cancelled"))
        records[id]?.cancelledHere = true
        finish(id, TransferState.CANCELLED)
    }

    /** Starts a failed or cancelled transfer again, whichever side sends. */
    @Synchronized fun retry(id: UUID) {
        val transfer = find(id)?.takeIf { it.canRetry } ?: return
        records[id]?.stuck = 0
        reset(id)
        if (outbox == null) return finish(id, TransferState.FAILED, TransferProblem.DISCONNECTED)
        if (transfer.incoming) post(MessageType.FILE_RETRY, FileAccept(id.toString())) else wake.trySend(Unit)
    }

    /** Takes a finished transfer off the list. A received file stays. */
    @Synchronized fun clear(id: UUID) {
        if (find(id)?.isRunning != false) return
        records.remove(id)?.let { it.attempt++; it.drop(); it.source?.close() }
        _transfers.update { list -> list.filter { it.id != id } }
    }

    private fun trim() = _transfers.value.filter { !it.isRunning }.drop(KEPT).forEach { clear(it.id) }

    private fun Record.drop() { kept?.let { runCatching { it.sink.abort() } }; kept = null }

    /** Leaves what has arrived so far, in case the Mac can go on from there. */
    private fun reset(id: UUID) {
        records[id]?.apply {
            attempt++; hash = MessageDigest.getInstance("SHA-256"); speed = SpeedMeter(); lastShown = 0; received = 0
            cancelledHere = false; mayRestart = false; allowance = 0; since = now()
        }
        change(id) { it.copy(state = TransferState.WAITING, problem = null, bytes = 0, bytesPerSecond = 0, interrupted = false) }
    }

    /** Ends the current attempt and cleans up after it. */
    private fun finish(id: UUID, state: TransferState, problem: TransferProblem? = null, saved: FileSink.Saved? = null) {
        val record = records[id] ?: return
        record.attempt++
        record.answer?.complete(null)
        record.sink?.let { runCatching { it.abort() } }
        record.sink = null
        record.drop()
        change(id) {
            it.copy(state = state, problem = problem, bytesPerSecond = 0, interrupted = false, location = saved?.location, name = saved?.name ?: it.name,
                bytes = if (state == TransferState.DONE) it.size else it.bytes)
        }
        if (state == TransferState.DONE) record.source?.close()
    }

    /** The connection dropped, so wait for it instead of giving up. */
    private fun interrupt(id: UUID) {
        val record = records[id] ?: return
        val transfer = find(id) ?: return
        if (unpaired || transfer.incoming && !record.resumable) return finish(id, TransferState.FAILED, TransferProblem.DISCONNECTED)
        val attempt = ++record.attempt
        record.answer?.complete(null)
        record.sink?.let { if (record.received > 0) record.kept = Kept(it, record.hash, record.received) else runCatching { it.abort() } }
        record.sink = null
        change(id) { it.copy(state = TransferState.FAILED, problem = TransferProblem.DISCONNECTED, bytesPerSecond = 0, interrupted = true) }
        scope.launch {
            delay(timeouts.keepMs)
            giveUp(id, attempt)
        }
    }

    @Synchronized private fun giveUp(id: UUID, attempt: Int, keep: Boolean = false) {
        val record = records[id]?.takeIf { it.attempt == attempt } ?: return
        if (!keep) record.drop()
        change(id) { it.copy(interrupted = false) }
    }

    /** Goes on with what the last connection left unfinished. */
    private fun resume(session: CoroutineScope) {
        for (transfer in _transfers.value.filter { it.interrupted }) {
            val record = records[transfer.id] ?: continue
            if (transfer.incoming) {
                // The Mac offers it again, unless Nearlane was restarted there.
                val attempt = record.attempt
                session.launch { delay(timeouts.askMs); giveUp(transfer.id, attempt, keep = true) }
                continue
            }
            if (transfer.bytes > record.best) { record.best = transfer.bytes; record.stuck = 0 } else record.stuck++
            if (record.stuck > MAX_STUCK) giveUp(transfer.id, record.attempt) else reset(transfer.id)
        }
    }

    @Synchronized override fun forgotten() {
        unpaired = true
        _transfers.value.filter { it.interrupted }.forEach { finish(it.id, TransferState.FAILED, TransferProblem.DISCONNECTED) }
    }

    private fun progress(id: UUID, record: Record, bytes: Long) {
        val speed = record.speed.add(bytes)
        val now = System.nanoTime() / 1_000_000
        if (now - record.lastShown < 100) return
        record.lastShown = now
        change(id) { it.copy(bytes = bytes, bytesPerSecond = speed) }
    }

    // Session

    override val handles = setOf(
        MessageType.FILE_OFFER, MessageType.FILE_ACCEPT, MessageType.FILE_REJECT, MessageType.FILE_COMPLETE,
        MessageType.FILE_RESULT, MessageType.FILE_CANCEL, MessageType.FILE_RETRY,
    )

    override suspend fun session(send: Outbox) = coroutineScope {
        val queue = Queue<Envelope>(Queue.UNLIMITED)
        synchronized(this@FileRelay) { outbox = queue; unpaired = false; resume(this) }
        try {
            launch { for (message in queue) send(message) }
            launch { expireSilence() }
            while (true) {
                // One file at a time, oldest first.
                val next = _transfers.value.lastOrNull { !it.incoming && it.state == TransferState.WAITING }
                if (next == null) wake.receive() else transmit(next.id, send)
            }
        } finally {
            synchronized(this@FileRelay) {
                if (outbox === queue) {
                    outbox = null
                    _transfers.value.filter { it.isRunning }.forEach { interrupt(it.id) }
                }
            }
        }
    }

    /** Neither a retry the Mac never answers nor a file that stops arriving may wait for ever. */
    private suspend fun expireSilence() {
        while (true) {
            // Only look at the clock while there is something to wait for.
            transfers.first { list -> list.any { it.incoming && it.isRunning } }
            delay(minOf(timeouts.askMs, timeouts.stallMs) / 4)
            synchronized(this) {
                val now = now()
                val incoming = _transfers.value.filter { it.incoming && it.isRunning }
                val arriving = incoming.filter { it.state == TransferState.ACTIVE }
                for (transfer in arriving) {
                    val record = records[transfer.id] ?: continue
                    if (now - record.since < timeouts.stallMs + record.allowance) continue
                    post(MessageType.FILE_CANCEL, FileStop(transfer.id.toString(), TransferProblem.STALLED.wire))
                    finish(transfer.id, TransferState.FAILED, TransferProblem.STALLED)
                }
                if (arriving.isNotEmpty() || now - lastData < timeouts.askMs) return@synchronized
                incoming.filter { now - (records[it.id]?.since ?: 0) >= timeouts.askMs }.forEach { finish(it.id, TransferState.FAILED, TransferProblem.DISCONNECTED) }
            }
        }
    }

    private suspend fun transmit(id: UUID, send: Outbox) {
        val record = records[id]
        val source = record?.source ?: return finish(id, TransferState.FAILED, TransferProblem.GONE)
        val answer = CompletableDeferred<Envelope?>()
        val attempt = synchronized(this) {
            if (find(id)?.state != TransferState.WAITING) return
            val name = find(id)?.name ?: return
            record.answer = answer
            change(id) { it.copy(state = TransferState.ACTIVE) }
            post(MessageType.FILE_OFFER, FileOffer(id.toString(), name, source.size, source.mimeType, resume = true))?.let { expected[it.id] = answer }
            record.attempt
        }
        fun live() = record.attempt == attempt
        fun stop(problem: TransferProblem, tell: Boolean) = synchronized(this) {
            if (!live()) return@synchronized
            if (tell) post(MessageType.FILE_CANCEL, FileStop(id.toString(), problem.wire))
            finish(id, TransferState.FAILED, problem)
        }
        // The Mac may be asking the person for access to a folder.
        val reply = withTimeoutOrNull(60_000) { answer.await() }
        if (!live()) return
        when (reply?.knownType) {
            MessageType.FILE_ACCEPT -> Unit
            MessageType.FILE_REJECT -> {
                val reason = reply.body<FileStop>().reason
                if (reason != "cancelled") return stop(TransferProblem.of(reason), false)
                return synchronized(this) { if (live()) finish(id, TransferState.CANCELLED) }
            }
            else -> return stop(TransferProblem.DISCONNECTED, true)
        }

        // Not the record's, because a retry can start while this loop is still handling its last chunk.
        var hash = MessageDigest.getInstance("SHA-256")
        var sent = 0L
        val accept = reply.body<FileAccept>()
        val frame = ByteArray(FileChunk.HEADER + FileChunk.MAX_DATA)
        val readable = withContext(Dispatchers.IO) {
            val had = accept.offset?.takeIf { it in 1..source.size && accept.sha256 != null } ?: 0
            var input = try { source.open() } catch (_: Exception) { return@withContext false }
            if (had > 0) {
                // Go on from there if the file still begins with what the Mac has, or else from the beginning.
                if (input.hashInto(hash, had, frame, ::live) && hash.sum() == accept.sha256) {
                    sent = had
                    synchronized(this@FileRelay) { if (live()) change(id) { it.copy(bytes = had) } }
                } else {
                    input.close()
                    hash = MessageDigest.getInstance("SHA-256")
                    input = try { source.open() } catch (_: Exception) { return@withContext false }
                }
            }
            input.use {
                while (sent < source.size && live()) {
                    val want = minOf(FileChunk.MAX_DATA.toLong(), source.size - sent).toInt()
                    val got = try { it.readNBytesInto(frame, FileChunk.HEADER, want) } catch (_: IOException) { -1 }
                    // A file that shrank while being sent ends early.
                    if (got != want) return@withContext false
                    hash.update(frame, FileChunk.HEADER, want)
                    FileChunk.header(frame, id, sent)
                    send.chunk(frame, FileChunk.HEADER + want)
                    sent += want
                    synchronized(this@FileRelay) { if (live()) progress(id, record, sent) }
                }
            }
            true
        }
        if (!live()) return
        if (!readable) return stop(TransferProblem.UNREADABLE, true)

        val result = CompletableDeferred<Envelope?>()
        synchronized(this) {
            if (!live()) return
            record.answer = result
            post(MessageType.FILE_COMPLETE, FileComplete(id.toString(), hash.digest().base64Url()))?.let { expected[it.id] = result }
        }
        val outcome = withTimeoutOrNull(60_000) { result.await() }
        if (!live()) return
        val status = outcome?.takeIf { it.knownType == MessageType.FILE_RESULT }?.body<FileResult>()?.status
        when (status) {
            "saved" -> synchronized(this) { if (live()) finish(id, TransferState.DONE) }
            null -> stop(TransferProblem.DISCONNECTED, true)
            else -> stop(TransferProblem.of(status), false)
        }
    }

    /** The hash so far, without ending it. */
    private fun MessageDigest.sum() = (clone() as MessageDigest).digest().base64Url()

    /** Returns false when the file is shorter than that, can't be read or is no longer wanted. */
    private fun InputStream.hashInto(hash: MessageDigest, length: Long, buffer: ByteArray, live: () -> Boolean): Boolean {
        var left = length
        while (left > 0) {
            if (!live()) return false
            val got = try { read(buffer, 0, minOf(buffer.size.toLong(), left).toInt()) } catch (_: IOException) { -1 }
            if (got <= 0) return false
            hash.update(buffer, 0, got)
            left -= got
        }
        return true
    }

    private fun InputStream.readNBytesInto(buffer: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) { val n = read(buffer, offset + total, length - total); if (n < 0) break; total += n }
        return total
    }

    /** Answers we are waiting for, by the ID of the message that asked. */
    private val expected = ConcurrentHashMap<String, CompletableDeferred<Envelope?>>()

    override suspend fun handle(message: Envelope): Envelope? = when (message.knownType) {
        MessageType.FILE_OFFER -> withContext(Dispatchers.IO) { receiveOffer(message.body(), message.id) }
        MessageType.FILE_COMPLETE -> withContext(Dispatchers.IO) { receiveComplete(message.body(), message.id) }
        MessageType.FILE_ACCEPT, MessageType.FILE_REJECT, MessageType.FILE_RESULT -> { message.re?.let { expected.remove(it)?.complete(message) }; null }
        MessageType.FILE_CANCEL -> {
            val stop = message.body<FileStop>()
            synchronized(this) {
                val transfer = parseId(stop.transferId)?.let(::find)
                if (transfer?.isRunning == true) {
                    if (stop.reason == "cancelled") finish(transfer.id, TransferState.CANCELLED)
                    else finish(transfer.id, TransferState.FAILED, TransferProblem.of(stop.reason))
                }
            }
            null
        }
        MessageType.FILE_RETRY -> {
            val asked = message.body<FileAccept>().transferId
            val transfer = parseId(asked)?.let(::find)
            // It may be on its way already.
            if (transfer != null && !transfer.incoming && transfer.state != TransferState.DONE) { retry(transfer.id); null }
            else Envelope.of(MessageType.FILE_CANCEL, FileStop(asked, "gone"))
        }
        else -> null
    }

    // Receiving. The session reads the next frame only when these return, so a slow disk slows the Mac down.

    private fun parseId(text: String): UUID? = try { UUID.fromString(text).takeIf { it.toString() == text.lowercase() } } catch (_: IllegalArgumentException) { null }

    @Synchronized private fun receiveOffer(offer: FileOffer, re: String): Envelope {
        fun reject(reason: String) = Envelope.of(MessageType.FILE_REJECT, FileStop(offer.transferId, reason), re)
        val id = parseId(offer.transferId)
        if (id == null || offer.size < 0) return reject("bad_request")
        if (offer.size > MAX_SIZE) return reject(TransferProblem.TOO_LARGE.wire)
        val known = find(id)
        if (known != null) {
            if (!known.incoming || known.state == TransferState.ACTIVE || known.state == TransferState.DONE) return reject("bad_request")
            if (records[id]?.cancelledHere == true) return reject("cancelled")
        }
        val arriving = _transfers.value.filter { it.incoming && it.state == TransferState.ACTIVE }
        if (arriving.size >= MAX_INCOMING) return reject(TransferProblem.BUSY.wire)
        if (known != null) reset(id) else {
            records[id] = Record(null)
            _transfers.update { listOf(Transfer(id, true, "", 0, "")) + it }
            trim()
        }
        val name = FileNames.safe(offer.name)
        change(id) { it.copy(name = name, size = offer.size, mimeType = offer.mimeType, state = TransferState.ACTIVE) }
        val record = records.getValue(id)
        record.resumable = offer.resume == true
        record.since = now()
        val kept = record.kept?.takeIf { record.resumable && it.received <= offer.size }
        if (kept != null) {
            record.kept = null
            record.sink = kept.sink
            record.hash = kept.hash
            record.received = kept.received
            record.mayRestart = true
            // The Mac first reads all of that again.
            record.allowance = kept.received / CHECK_BYTES_PER_MS
            change(id) { it.copy(bytes = kept.received) }
            return Envelope.of(MessageType.FILE_ACCEPT, FileAccept(offer.transferId, kept.received, kept.hash.sum()), re)
        }
        record.drop()
        return try {
            // The storage still counts this as free.
            val reserved = arriving.sumOf { it.size - (records[it.id]?.received ?: 0) }
            record.sink = store.create(name, offer.size, offer.mimeType, reserved)
            Envelope.of(MessageType.FILE_ACCEPT, FileAccept(offer.transferId), re)
        } catch (e: Exception) {
            val problem = if (e is NoSpaceException) TransferProblem.NO_SPACE else TransferProblem.SAVE_FAILED
            finish(id, TransferState.FAILED, problem)
            reject(problem.wire)
        }
    }

    override suspend fun chunk(body: ByteArray): Unit = withContext(Dispatchers.IO) { receiveChunk(body) }

    @Synchronized private fun receiveChunk(body: ByteArray) {
        if (body.size <= FileChunk.HEADER || body.size > FileChunk.HEADER + FileChunk.MAX_DATA) return
        val head = ByteBuffer.wrap(body)
        val id = UUID(head.long, head.long)
        val offset = head.long
        val record = records[id] ?: return
        val sink = record.sink ?: return
        val length = body.size - FileChunk.HEADER
        val again = offset == 0L && record.mayRestart
        record.mayRestart = false
        record.since = now()
        record.allowance = 0
        lastData = record.since
        if (again) { record.received = 0; record.hash = MessageDigest.getInstance("SHA-256") }
        val problem = when {
            offset != record.received || length > (find(id)?.size ?: 0) - offset -> TransferProblem.SAVE_FAILED
            else -> try { if (again) sink.restart(); sink.write(body, FileChunk.HEADER, length); null } catch (_: NoSpaceException) { TransferProblem.NO_SPACE } catch (_: Exception) { TransferProblem.SAVE_FAILED }
        }
        if (problem != null) {
            post(MessageType.FILE_CANCEL, FileStop(id.toString(), problem.wire))
            finish(id, TransferState.FAILED, problem)
            return
        }
        record.hash.update(body, FileChunk.HEADER, length)
        record.received = offset + length
        progress(id, record, record.received)
    }

    @Synchronized private fun receiveComplete(message: FileComplete, re: String): Envelope? {
        fun answer(status: String) = Envelope.of(MessageType.FILE_RESULT, FileResult(message.transferId, status), re)
        val id = parseId(message.transferId) ?: return null
        val record = records[id] ?: return null
        val sink = record.sink ?: return null
        if (record.received != find(id)?.size || record.hash.digest().base64Url() != message.sha256) {
            finish(id, TransferState.FAILED, TransferProblem.CHECKSUM)
            return answer(TransferProblem.CHECKSUM.wire)
        }
        return try {
            val saved = sink.commit()
            record.sink = null
            finish(id, TransferState.DONE, saved = saved)
            answer("saved")
        } catch (_: Exception) {
            finish(id, TransferState.FAILED, TransferProblem.SAVE_FAILED)
            answer(TransferProblem.SAVE_FAILED.wire)
        }
    }

    companion object {
        const val MAX_SIZE = 1L shl 40
        private const val KEPT = 50
        /** Files arriving at once. Nearlane on the Mac sends one at a time. */
        private const val MAX_INCOMING = 3
        private const val MAX_STUCK = 5
        private const val CHECK_BYTES_PER_MS = 20_000L
    }
}

/** The phone's photos, as far as the person allows. Implemented by the Android app. */
interface PhotoLibrary {
    fun list(offset: Int, limit: Int): PhotosListResult
    /** A JPEG no larger than [maxPixels] on its longest side and [PhotoRelay.MAX_JPEG] bytes, or null. */
    fun image(id: String, maxPixels: Int): ByteArray?
    fun original(id: String): FileSource?
}

/** Recent photos for the Mac. Nothing leaves the phone until the Mac asks. */
class PhotoRelay(private val files: FileRelay, private val library: PhotoLibrary) : SessionFeature {
    private val changes = Queue<Unit>(Queue.CONFLATED)

    /** Photos or access changed. */
    fun changed() { changes.trySend(Unit) }

    override val handles = setOf(MessageType.PHOTOS_LIST, MessageType.PHOTOS_IMAGE, MessageType.PHOTOS_GET)

    /** Pictures to make, oldest first, each with the messages that asked for it. */
    private val images = LinkedHashMap<PhotosImage, MutableList<String>>()
    private val lists = ArrayDeque<Pair<PhotosList, String>>()
    private val originals = LinkedHashMap<String, PhotosGet>()
    private val ready = Queue<Unit>(Queue.CONFLATED)

    @Synchronized private fun forget() { images.clear(); lists.clear(); originals.clear() }

    override suspend fun session(send: Outbox) = coroutineScope {
        forget() // Requests from an earlier connection.
        // Thumbnails take a while to make, so they must not hold up the connection.
        repeat(WORKERS) {
            launch(Dispatchers.IO) {
                while (true) {
                    val job = next()
                    if (job == null) { ready.receive(); continue }
                    // There may be work for the others too.
                    ready.trySend(Unit)
                    job().forEach { send(it) }
                }
            }
        }
        for (change in changes) {
            send(Envelope.of(MessageType.PHOTOS_CHANGED, Empty()))
            // Saving one picture touches the library several times.
            delay(1_000)
        }
    }

    /** The newest picture first, because that is what the Mac is showing after someone scrolled. */
    @Synchronized private fun next(): (() -> List<Envelope>)? {
        lists.removeFirstOrNull()?.let { (ask, id) ->
            return { listOf(Envelope.of(MessageType.PHOTOS_LIST_RESULT, library.list(ask.offset.coerceAtLeast(0), ask.limit.coerceIn(1, 200)), id)) }
        }
        originals.keys.firstOrNull()?.let { key ->
            val ask = originals.remove(key) ?: return null
            return { listOfNotNull(original(ask)) }
        }
        val ask = images.keys.lastOrNull() ?: return null
        val ids = images.remove(ask).orEmpty()
        return {
            val jpeg = library.image(ask.id, ask.maxPixels)?.takeIf { it.size <= MAX_JPEG }?.base64Url().orEmpty()
            ids.map { Envelope.of(MessageType.PHOTOS_IMAGE_DATA, PhotosImageData(ask.id, jpeg), it) }
        }
    }

    private fun original(ask: PhotosGet): Envelope? {
        fun stop(problem: TransferProblem) = Envelope.of(MessageType.FILE_CANCEL, FileStop(ask.transferId, problem.wire))
        val id = try { UUID.fromString(ask.transferId) } catch (_: IllegalArgumentException) { return stop(TransferProblem.GONE) }
        // On its way already.
        if (files.find(id)?.isRunning == true) return null
        // Each one waiting keeps a file open.
        if (files.transfers.value.count { !it.incoming && it.isRunning } >= MAX_ORIGINALS) return stop(TransferProblem.BUSY)
        files.send(library.original(ask.id) ?: return stop(TransferProblem.GONE), id)
        return null
    }

    override suspend fun handle(message: Envelope): Envelope? {
        val refusal = when (message.knownType) {
            MessageType.PHOTOS_LIST -> add(message.body<PhotosList>(), message.id)
            MessageType.PHOTOS_IMAGE -> add(message.body<PhotosImage>().let { it.copy(maxPixels = it.maxPixels.coerceIn(64, 2_560)) }, message.id)
            MessageType.PHOTOS_GET -> add(message.body<PhotosGet>())
            else -> null
        }
        ready.trySend(Unit)
        return refusal
    }

    // Each returns the answer when there is too much to do already.

    @Synchronized private fun add(ask: PhotosList, id: String): Envelope? {
        if (lists.size >= MAX_LISTS) return Envelope.of(MessageType.ERROR, ErrorPayload(ErrorCode.BUSY, "Too many requests at once."), id)
        lists.addLast(ask to id)
        return null
    }

    @Synchronized private fun add(ask: PhotosImage, id: String): Envelope? {
        val ids = images.remove(ask) ?: mutableListOf()
        val full = ids.size >= MAX_REPEATS || images.size >= MAX_IMAGES
        if (!full) ids += id
        if (ids.isNotEmpty()) images[ask] = ids
        return if (full) Envelope.of(MessageType.PHOTOS_IMAGE_DATA, PhotosImageData(ask.id, ""), id) else null
    }

    @Synchronized private fun add(ask: PhotosGet): Envelope? {
        if (originals.size >= MAX_ORIGINALS && ask.transferId !in originals) return Envelope.of(MessageType.FILE_CANCEL, FileStop(ask.transferId, TransferProblem.BUSY.wire))
        originals[ask.transferId] = ask
        return null
    }

    companion object {
        const val MAX_JPEG = 700 * 1024
        private const val WORKERS = 3
        internal const val MAX_IMAGES = 64
        private const val MAX_REPEATS = 8
        private const val MAX_LISTS = 16
        internal const val MAX_ORIGINALS = 200
    }
}
