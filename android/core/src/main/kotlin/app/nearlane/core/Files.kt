package app.nearlane.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    UNREADABLE("unreadable"), GONE("gone");

    companion object { fun of(wire: String?) = entries.firstOrNull { it.wire == wire } ?: SAVE_FAILED }
}

data class Transfer(
    val id: UUID, val incoming: Boolean, val name: String, val size: Long, val mimeType: String,
    val state: TransferState = TransferState.WAITING, val problem: TransferProblem? = null,
    val bytes: Long = 0, val bytesPerSecond: Long = 0,
    /** Where a received file is, in the form the [FileStore] uses. */
    val location: String? = null,
    val started: Long = System.currentTimeMillis(),
) {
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
    /** Prepares a hidden or temporary file. Throws [NoSpaceException] when it won't fit. */
    fun create(name: String, size: Long, mimeType: String): FileSink
}

interface FileSink {
    fun write(bytes: ByteArray, offset: Int, length: Int)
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

/** Sends and receives files. See "Files" in PROTOCOL.md. */
class FileRelay(private val store: FileStore) : SessionFeature {
    private class Record(val source: FileSource?) {
        /** Changes whenever a transfer starts or stops, so work for an earlier attempt can tell it is stale. */
        @Volatile var attempt = 0
        var answer: CompletableDeferred<Envelope?>? = null
        var sink: FileSink? = null
        var hash: MessageDigest = MessageDigest.getInstance("SHA-256")
        var speed = SpeedMeter()
        var lastShown = 0L
        var received = 0L
    }

    private val records = ConcurrentHashMap<UUID, Record>()
    private val _transfers = MutableStateFlow(emptyList<Transfer>())
    /** Newest first. In memory only. */
    val transfers: StateFlow<List<Transfer>> = _transfers.asStateFlow()

    /** Control messages leave in order, so a cancel can never overtake the offer that follows it. */
    private var outbox: Queue<Envelope>? = null
    private val wake = Queue<Unit>(Queue.CONFLATED)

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
        if (find(id)?.isRunning != true) return
        post(MessageType.FILE_CANCEL, FileStop(id.toString(), "cancelled"))
        finish(id, TransferState.CANCELLED)
    }

    /** Starts a failed or cancelled transfer again, whichever side sends. */
    @Synchronized fun retry(id: UUID) {
        val transfer = find(id)?.takeIf { it.canRetry } ?: return
        reset(id)
        if (outbox == null) return finish(id, TransferState.FAILED, TransferProblem.DISCONNECTED)
        if (transfer.incoming) post(MessageType.FILE_RETRY, FileAccept(id.toString())) else wake.trySend(Unit)
    }

    /** Takes a finished transfer off the list. A received file stays. */
    @Synchronized fun clear(id: UUID) {
        if (find(id)?.isRunning != false) return
        records.remove(id)?.source?.close()
        _transfers.update { list -> list.filter { it.id != id } }
    }

    private fun trim() = _transfers.value.filter { !it.isRunning }.drop(KEPT).forEach { clear(it.id) }

    private fun reset(id: UUID) {
        records[id]?.apply { attempt++; hash = MessageDigest.getInstance("SHA-256"); speed = SpeedMeter(); lastShown = 0; received = 0 }
        change(id) { it.copy(state = TransferState.WAITING, problem = null, bytes = 0, bytesPerSecond = 0) }
    }

    /** Ends the current attempt and cleans up after it. */
    private fun finish(id: UUID, state: TransferState, problem: TransferProblem? = null, saved: FileSink.Saved? = null) {
        val record = records[id] ?: return
        record.attempt++
        record.answer?.complete(null)
        record.sink?.let { runCatching { it.abort() } }
        record.sink = null
        change(id) {
            it.copy(state = state, problem = problem, bytesPerSecond = 0, location = saved?.location, name = saved?.name ?: it.name,
                bytes = if (state == TransferState.DONE) it.size else it.bytes)
        }
        if (state == TransferState.DONE) record.source?.close()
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
        synchronized(this@FileRelay) { outbox = queue }
        try {
            launch { for (message in queue) send(message) }
            launch { expireSilentRetries() }
            while (true) {
                // One file at a time, oldest first.
                val next = _transfers.value.lastOrNull { !it.incoming && it.state == TransferState.WAITING }
                if (next == null) wake.receive() else transmit(next.id, send)
            }
        } finally {
            synchronized(this@FileRelay) {
                if (outbox === queue) {
                    outbox = null
                    _transfers.value.filter { it.isRunning }.forEach { finish(it.id, TransferState.FAILED, TransferProblem.DISCONNECTED) }
                }
            }
        }
    }

    /** A retry the Mac never answers should not wait for ever. */
    private suspend fun expireSilentRetries() {
        val since = HashMap<UUID, Int>()
        while (true) {
            delay(20_000)
            synchronized(this) {
                val waiting = _transfers.value.filter { it.incoming && it.state == TransferState.WAITING }.map { it.id }
                waiting.filter { since[it] == records[it]?.attempt }.forEach { finish(it, TransferState.FAILED, TransferProblem.DISCONNECTED) }
                since.clear()
                waiting.forEach { id -> records[id]?.let { since[id] = it.attempt } }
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
            post(MessageType.FILE_OFFER, FileOffer(id.toString(), name, source.size, source.mimeType))?.let { expected[it.id] = answer }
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
            MessageType.FILE_REJECT -> return stop(TransferProblem.of(reply.body<FileStop>().reason), false)
            else -> return stop(TransferProblem.DISCONNECTED, true)
        }

        // Not the record's, because a retry can start while this loop is still handling its last chunk.
        val hash = MessageDigest.getInstance("SHA-256")
        var sent = 0L
        val frame = ByteArray(FileChunk.HEADER + FileChunk.MAX_DATA)
        val readable = withContext(Dispatchers.IO) {
            val input = try { source.open() } catch (_: Exception) { return@withContext false }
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
            if (transfer != null && !transfer.incoming && transfer.canRetry) { retry(transfer.id); null }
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
        val known = find(id)
        if (known != null) {
            if (!known.incoming || known.state == TransferState.ACTIVE || known.state == TransferState.DONE) return reject("bad_request")
            reset(id)
        } else {
            records[id] = Record(null)
            _transfers.update { listOf(Transfer(id, true, "", 0, "")) + it }
            trim()
        }
        val name = FileNames.safe(offer.name)
        change(id) { it.copy(name = name, size = offer.size, mimeType = offer.mimeType, state = TransferState.ACTIVE) }
        return try {
            records.getValue(id).sink = store.create(name, offer.size, offer.mimeType)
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
        val problem = when {
            offset != record.received || offset + length > (find(id)?.size ?: 0) -> TransferProblem.SAVE_FAILED
            else -> try { sink.write(body, FileChunk.HEADER, length); null } catch (_: NoSpaceException) { TransferProblem.NO_SPACE } catch (_: Exception) { TransferProblem.SAVE_FAILED }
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

    private companion object { const val KEPT = 50 }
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
    private val work = Queue<suspend () -> Envelope?>(Queue.UNLIMITED)

    override suspend fun session(send: Outbox) = coroutineScope {
        while (work.tryReceive().isSuccess) { /* Requests from an earlier connection. */ }
        // Thumbnails take a while to make, so they must not hold up the connection.
        repeat(WORKERS) { launch(Dispatchers.IO) { for (job in work) job()?.let { send(it) } } }
        for (change in changes) {
            send(Envelope.of(MessageType.PHOTOS_CHANGED, Empty()))
            // Saving one picture touches the library several times.
            delay(1_000)
        }
    }

    override suspend fun handle(message: Envelope): Envelope? {
        when (message.knownType) {
            MessageType.PHOTOS_LIST -> message.body<PhotosList>().let { ask ->
                work.trySend { Envelope.of(MessageType.PHOTOS_LIST_RESULT, library.list(ask.offset.coerceAtLeast(0), ask.limit.coerceIn(1, 200)), message.id) }
            }
            MessageType.PHOTOS_IMAGE -> message.body<PhotosImage>().let { ask ->
                work.trySend {
                    val jpeg = library.image(ask.id, ask.maxPixels.coerceIn(64, 2_560))?.takeIf { it.size <= MAX_JPEG }
                    Envelope.of(MessageType.PHOTOS_IMAGE_DATA, PhotosImageData(ask.id, jpeg?.base64Url().orEmpty()), message.id)
                }
            }
            MessageType.PHOTOS_GET -> message.body<PhotosGet>().let { ask ->
                work.trySend {
                    val id = try { UUID.fromString(ask.transferId) } catch (_: IllegalArgumentException) { null }
                    val source = if (id == null || files.find(id)?.isRunning == true) null else library.original(ask.id)
                    if (id == null || source == null) Envelope.of(MessageType.FILE_CANCEL, FileStop(ask.transferId, "gone")) else { files.send(source, id); null }
                }
            }
            else -> Unit
        }
        return null
    }

    companion object {
        const val MAX_JPEG = 700 * 1024
        private const val WORKERS = 3
    }
}
