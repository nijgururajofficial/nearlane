package app.nearlane.android

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import androidx.core.os.bundleOf
import app.nearlane.core.FileSource
import app.nearlane.core.PhotoInfo
import app.nearlane.core.PhotoLibrary
import app.nearlane.core.PhotoRelay
import app.nearlane.core.PhotosListResult
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PhotoAccess(val wire: String) {
    ALL("all"), LIMITED("limited"), NONE("none"),
    /** Some photos were chosen, but All files access hides from us which ones. */
    UNCLEAR("none"),
}

/** The phone's pictures through MediaStore. The Mac sees only what the person has allowed. */
class PhonePhotos(private val context: Context) : PhotoLibrary {
    private val resolver = context.contentResolver
    private val _access = MutableStateFlow(readAccess())
    val access: StateFlow<PhotoAccess> = _access.asStateFlow()

    /** Set once, before the connection starts. */
    var relay: PhotoRelay? = null

    fun start() = resolver.registerContentObserver(IMAGES, true, object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { relay?.changed() }
    })

    /** Android says nothing when access changes. [always] is for choosing different photos, which looks the same from here. */
    fun refreshAccess(always: Boolean = false) {
        val now = readAccess()
        if (now == _access.value && !always) return
        _access.value = now
        relay?.changed()
    }

    private fun has(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun readAccess() = when {
        has(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) -> PhotoAccess.ALL
        // All files access would let us read every picture, but people allow that only for the wallpaper.
        Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ->
            if (Environment.isExternalStorageManager()) PhotoAccess.UNCLEAR else PhotoAccess.LIMITED
        else -> PhotoAccess.NONE
    }

    private val allowed get() = readAccess() == PhotoAccess.ALL || readAccess() == PhotoAccess.LIMITED

    private fun uri(id: String): Uri? = id.toLongOrNull()?.takeIf { allowed }?.let { ContentUris.withAppendedId(IMAGES, it) }

    override fun list(offset: Int, limit: Int): PhotosListResult {
        refreshAccess()
        val access = _access.value
        if (!allowed) return PhotosListResult(access.wire, emptyList())
        val photos = try { query(IMAGES, offset, limit) } catch (_: SecurityException) { emptyList() }
        return PhotosListResult(access.wire, photos)
    }

    private fun query(from: Uri, offset: Int, limit: Int): List<PhotoInfo> {
        val columns = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.MIME_TYPE,
        )
        val order = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
        // Android 10 knows no limit here, but takes one as part of the order. Later versions refuse that.
        val rows = if (Build.VERSION.SDK_INT >= 30) resolver.query(from, columns, bundleOf(
            ContentResolver.QUERY_ARG_SQL_SORT_ORDER to order, ContentResolver.QUERY_ARG_LIMIT to limit, ContentResolver.QUERY_ARG_OFFSET to offset,
        ), null) else resolver.query(from, columns, null, null, "$order LIMIT $limit OFFSET $offset")
        return rows?.use { row ->
            buildList {
                if (row.moveToFirst()) do {
                    add(PhotoInfo(
                        id = row.getLong(0).toString(), name = row.getString(1) ?: "Photo.jpg",
                        // Screenshots and downloads often have no date taken.
                        takenAt = if (row.isNull(2) || row.getLong(2) <= 0) row.getLong(3) * 1_000 else row.getLong(2),
                        width = row.getInt(4), height = row.getInt(5), size = row.getLong(6), mimeType = row.getString(7) ?: "image/jpeg",
                    ))
                } while (size < limit && row.moveToNext())
            }
        }.orEmpty()
    }

    override fun image(id: String, maxPixels: Int): ByteArray? {
        val uri = uri(id) ?: return null
        val bitmap = try {
            // Android keeps small ones ready.
            if (maxPixels <= 512) thumbnail(uri, maxPixels) else decode(uri, maxPixels)
        } catch (_: IOException) { return null } catch (_: SecurityException) { return null } catch (_: OutOfMemoryError) { return null }
        for (quality in listOf(85, 70, 50, 30)) {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= PhotoRelay.MAX_JPEG) return out.toByteArray()
        }
        return null
    }

    /** Android can't make one for some formats and for pictures it has not looked at yet. */
    private fun thumbnail(uri: Uri, maxPixels: Int): Bitmap =
        try { resolver.loadThumbnail(uri, Size(maxPixels, maxPixels), null) } catch (_: IOException) { decode(uri, maxPixels) }

    private fun decode(uri: Uri, maxPixels: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
        val scale = minOf(1f, maxPixels.toFloat() / maxOf(info.size.width, info.size.height))
        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    override fun original(id: String): FileSource? = uri(id)?.let { SharedFile.open(context, it) }

    companion object {
        private val IMAGES: Uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

        /** What to ask for. On Android 14 and later the person can also choose only some photos. */
        val permissions: Array<String> = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
}
