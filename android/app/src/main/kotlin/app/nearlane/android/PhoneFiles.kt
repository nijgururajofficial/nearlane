package app.nearlane.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.storage.StorageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import app.nearlane.core.FileNames
import app.nearlane.core.FileRelay
import app.nearlane.core.FileSink
import app.nearlane.core.FileSource
import app.nearlane.core.FileStore
import app.nearlane.core.NoSpaceException
import app.nearlane.core.Transfer
import app.nearlane.core.TransferProblem
import app.nearlane.core.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

private const val ANY = "application/octet-stream"

/** Saves files from the Mac in Downloads/Nearlane. Needs no permission, and other apps can open them. */
class DownloadsStore(private val context: Context) : FileStore {
    private val resolver = context.contentResolver

    override fun create(name: String, size: Long, mimeType: String, reserved: Long): FileSink {
        val storage = context.getSystemService(StorageManager::class.java)
        val free = storage.getAllocatableBytes(storage.getUuidForPath(Environment.getExternalStorageDirectory()))
        if (free - SPARE - reserved < size) throw NoSpaceException()
        // Hidden from other apps until it is complete. Android removes it by itself if we never get that far.
        val uri = insert(name) ?: insert("${System.currentTimeMillis()} $name") ?: throw IOException("Downloads refused the file")
        val file = try { resolver.openFileDescriptor(uri, "w") } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
        if (file == null) { resolver.delete(uri, null, null); throw IOException("Downloads refused the file") }
        return Sink(uri, file)
    }

    /** The type comes from the name, because Android adds an extension of its own when the two disagree. */
    private fun insert(name: String): Uri? = try {
        resolver.insert(DOWNLOADS, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: ANY)
            put(MediaStore.Downloads.RELATIVE_PATH, FOLDER)
            put(MediaStore.Downloads.IS_PENDING, 1)
        })
    } catch (_: IllegalStateException) { null } // Too many files already have this name.

    private inner class Sink(private val uri: Uri, private val file: ParcelFileDescriptor) : FileSink {
        private val out = FileOutputStream(file.fileDescriptor)

        override fun write(bytes: ByteArray, offset: Int, length: Int) = try { out.write(bytes, offset, length) } catch (e: IOException) {
            throw if ((e.cause as? ErrnoException)?.errno == OsConstants.ENOSPC) NoSpaceException() else e
        }

        override fun restart() { out.channel.truncate(0) }

        override fun commit(): FileSink.Saved {
            file.fileDescriptor.sync()
            file.close()
            // Android picks "name (1).pdf" when the name is taken, so ask what it ended up as.
            if (resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) != 1) throw IOException("Could not publish")
            val name = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            return FileSink.Saved(name ?: throw IOException("The file disappeared"), uri.toString())
        }

        override fun abort() {
            runCatching { file.close() }
            resolver.delete(uri, null, null)
        }
    }

    private companion object {
        val DOWNLOADS: Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val FOLDER = "${Environment.DIRECTORY_DOWNLOADS}/Nearlane"
        const val SPARE = 50_000_000L
    }
}

/**
 * A file another app shared. Keeps it open, because permission to read it ends when the share screen closes, while a
 * retry can come much later.
 */
class SharedFile private constructor(
    override val name: String, override val size: Long, override val mimeType: String,
    private val file: ParcelFileDescriptor, private val copy: File?,
) : FileSource {
    override fun open(): InputStream = object : InputStream() {
        // Reads by position, so every attempt starts from the beginning of the same descriptor.
        private val channel: FileChannel = FileInputStream(file.fileDescriptor).channel
        private var position = 0L
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            channel.read(ByteBuffer.wrap(b, off, len), position).also { if (it > 0) position += it }
    }

    override fun close() {
        runCatching { file.close() }
        copy?.delete()
    }

    companion object {
        /** Blocking. Null when the file can't be read. */
        fun open(context: Context, uri: Uri): SharedFile? {
            // Only what the other app may give away. A file path could point into Nearlane's own storage.
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
            val resolver = context.contentResolver
            return try {
                val type = resolver.getType(uri)?.takeIf { '*' !in it } ?: ANY
                val shown = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                var name = FileNames.safe(shown ?: uri.lastPathSegment ?: "File")
                if ('.' !in name) MimeTypeMap.getSingleton().getExtensionFromMimeType(type)?.let { name = "$name.$it" }
                val direct = try { resolver.openFileDescriptor(uri, "r") } catch (_: IOException) { null }
                if (direct != null && direct.statSize >= 0) return SharedFile(name, direct.statSize, type, direct, null)
                direct?.close()
                // A stream made up as it is read. Its size is unknown until it has all been copied.
                val copy = File(outgoing(context).apply { mkdirs() }, UUID.randomUUID().toString())
                try {
                    resolver.openInputStream(uri)?.use { input -> copy.outputStream().use { input.copyTo(it) } } ?: return null
                    SharedFile(name, copy.length(), type, ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY), copy)
                } catch (e: IOException) { copy.delete(); throw e }
            } catch (_: IOException) { null } catch (_: RuntimeException) { null } // Other apps' providers throw all sorts.
        }

        private fun outgoing(context: Context) = File(context.cacheDir, "outgoing")
        /** Copies left by an earlier run have nothing to send them. */
        fun deleteLeftovers(context: Context) { outgoing(context).deleteRecursively() }
    }
}

/** Shows transfers as notifications and keeps the phone awake while one is running. */
class TransferNotices(private val context: Context, private val files: FileRelay, scope: CoroutineScope) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val wake = context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nearlane:files").apply { setReferenceCounted(false) }
    @Suppress("DEPRECATION") // Its replacement works only while the app is on screen.
    private val wifi = context.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nearlane:files").apply { setReferenceCounted(false) }
    private var before = emptyMap<UUID, Transfer>()

    init {
        // Buttons from an earlier run would have nothing to act on.
        notifications.activeNotifications.filter { it.notification.channelId == PROGRESS || it.notification.channelId == FINISHED }
            .forEach { notifications.cancel(it.tag, it.id) }
        scope.launch { files.transfers.collect(::show) }
        scope.launch { files.transfers.map { list -> list.any { it.isRunning } }.distinctUntilChanged().collect(::stayAwake) }
    }

    private fun stayAwake(on: Boolean) {
        if (on) { wake.acquire(60 * 60_000L); wifi.acquire() } else {
            if (wake.isHeld) wake.release()
            if (wifi.isHeld) wifi.release()
        }
    }

    private fun show(transfers: List<Transfer>) {
        for (transfer in transfers) {
            val old = before[transfer.id]
            if (old == null || old.state != transfer.state || old.interrupted != transfer.interrupted || transfer.state == TransferState.ACTIVE && percent(old) != percent(transfer)) post(transfer)
        }
        (before.keys - transfers.map { it.id }.toSet()).forEach { notifications.cancel(it.toString(), ID) }
        before = transfers.associateBy { it.id }
    }

    private fun percent(transfer: Transfer) = (transfer.fraction * 100).toInt()

    private fun post(transfer: Transfer) {
        val tag = transfer.id.toString()
        if (transfer.state == TransferState.CANCELLED) return notifications.cancel(tag, ID)
        notifications.createNotificationChannels(listOf(
            NotificationChannel(PROGRESS, "Files being sent", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            NotificationChannel(FINISHED, "Files sent and received", NotificationManager.IMPORTANCE_DEFAULT),
        ))
        val going = transfer.isRunning || transfer.interrupted
        val builder = NotificationCompat.Builder(context, if (going) PROGRESS else FINISHED).setSmallIcon(R.drawable.ic_mac)
            .setContentTitle(transfer.name).setContentText(describe(context, transfer)).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
        when (transfer.state) {
            TransferState.WAITING, TransferState.ACTIVE -> builder.setOngoing(true).setSilent(true).setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(100, percent(transfer), transfer.state == TransferState.WAITING)
                .addAction(0, "Cancel", ActionReceiver.file(context, ActionReceiver.CANCEL_FILE, transfer.id))
            TransferState.DONE -> {
                builder.setAutoCancel(true)
                val open = openIntent(transfer)
                if (open != null) {
                    val pending = PendingIntent.getActivity(context, transfer.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE)
                    builder.setContentIntent(pending).addAction(0, "Open", pending)
                } else builder.setSilent(true).setTimeoutAfter(6_000)
            }
            else -> if (transfer.interrupted) {
                builder.setSilent(true).addAction(0, "Cancel", ActionReceiver.file(context, ActionReceiver.CANCEL_FILE, transfer.id))
            } else builder.setAutoCancel(true).addAction(0, "Try Again", ActionReceiver.file(context, ActionReceiver.RETRY_FILE, transfer.id))
        }
        notifications.notify(tag, ID, builder.build())
    }

    companion object {
        private const val PROGRESS = "files"
        private const val FINISHED = "files_finished"
        private const val ID = 3

        /** Opens a received file in whichever app handles it. */
        fun openIntent(transfer: Transfer): Intent? = transfer.location?.takeIf { transfer.incoming }?.toUri()?.let { uri ->
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, MimeTypeMap.getSingleton().getMimeTypeFromExtension(transfer.name.substringAfterLast('.', "").lowercase()) ?: ANY)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun describe(context: Context, transfer: Transfer): String {
            fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
            return when (transfer.state) {
                TransferState.WAITING -> "Waiting"
                TransferState.ACTIVE -> "${if (transfer.incoming) "From" else "To"} your Mac, ${size(transfer.bytes)} of ${size(transfer.size)}" +
                    if (transfer.bytesPerSecond > 0) ", ${size(transfer.bytesPerSecond)}/s" else ""
                TransferState.DONE -> if (transfer.incoming) "Saved in Downloads/Nearlane, ${size(transfer.size)}" else "Sent to your Mac, ${size(transfer.size)}"
                TransferState.CANCELLED -> "Cancelled"
                TransferState.FAILED -> when (transfer.problem) {
                    TransferProblem.NO_SPACE -> if (transfer.incoming) "Not enough space on this phone" else "Not enough space on your Mac"
                    TransferProblem.CHECKSUM -> "The file was damaged on the way"
                    TransferProblem.UNREADABLE -> "The file couldn't be read"
                    TransferProblem.GONE -> "The file is no longer available"
                    TransferProblem.DISCONNECTED -> if (transfer.interrupted) "The connection dropped. It continues when your Mac is back." else "The connection dropped"
                    TransferProblem.BUSY -> "Too many files at once. Try again in a moment."
                    TransferProblem.STALLED -> "Your Mac stopped sending"
                    TransferProblem.TOO_LARGE -> "Too large to send"
                    TransferProblem.NOT_ALLOWED -> "Your Mac doesn't allow this"
                    else -> if (transfer.incoming) "Couldn't save the file" else "Your Mac couldn't save the file"
                }
            }
        }
    }
}
