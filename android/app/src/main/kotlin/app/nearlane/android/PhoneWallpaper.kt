package app.nearlane.android

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.graphics.drawable.toBitmap
import app.nearlane.core.TextStorage
import app.nearlane.core.WallpaperRelay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Shows the home screen wallpaper on the Mac. Android gives the picture only to apps with "All files access". Without
 * that the person can choose the picture themselves, or the Mac shows just its colours.
 */
class PhoneWallpaper(
    private val context: Context, private val relay: WallpaperRelay, private val storage: TextStorage, private val scope: CoroutineScope,
) {
    private val manager = WallpaperManager.getInstance(context)
    private val reading = Mutex()
    private val chosenFile = File(context.filesDir, "wallpaper.jpg")
    private val _chosen = MutableStateFlow(chosenFile.exists())
    /** True while a picture the person chose is used instead of the real wallpaper. */
    val chosen: StateFlow<Boolean> = _chosen.asStateFlow()
    private val _shared = MutableStateFlow(storage.read() != "off")
    val shared: StateFlow<Boolean> = _shared.asStateFlow()

    fun start() {
        manager.addOnColorsChangedListener({ _, which ->
            // The new picture can take a moment to be readable.
            if (which and WallpaperManager.FLAG_SYSTEM != 0) scope.launch { delay(1_000); refresh() }
        }, Handler(Looper.getMainLooper()))
        refresh()
    }

    fun setShared(on: Boolean) {
        storage.write(if (on) "on" else "off")
        _shared.value = on
        refresh()
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            reading.withLock { if (_shared.value) relay.share(if (_chosen.value) chosenFile.readBytes() else picture(), colors()) else relay.share(null, emptyList()) }
        }
    }

    /** Keeps a small private copy of a picture from the photo picker. Returns false when it can't be read. */
    suspend fun choose(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val jpeg = try {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val scale = minOf(1f, MAX_SIDE / maxOf(info.size.width, info.size.height))
                decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            jpeg(bitmap)
        } catch (_: IOException) { null } catch (_: SecurityException) { null } ?: return@withContext false
        reading.withLock { chosenFile.writeBytes(jpeg); _chosen.value = true }
        refresh()
        true
    }

    fun useRealWallpaper() {
        scope.launch(Dispatchers.IO) {
            reading.withLock { _chosen.value = false; chosenFile.delete() }
            refresh()
        }
    }

    private fun colors(): List<String> {
        val colors = manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
        val found = listOfNotNull(colors?.primaryColor, colors?.secondaryColor, colors?.tertiaryColor).map { it.toArgb() }
        // Samsung phones report none. Android picks the theme colours from the wallpaper, so they are the next best.
        val used = found.ifEmpty {
            if (Build.VERSION.SDK_INT < 31) emptyList()
            else listOf(context.getColor(android.R.color.system_accent1_600), context.getColor(android.R.color.system_accent1_300))
        }
        return used.map { "#%06X".format(it and 0xFFFFFF) }
    }

    /** For a live wallpaper Android returns an unrelated still picture. Samsung shows ordinary pictures through a live one. */
    private fun isLive(): Boolean {
        val info = manager.wallpaperInfo ?: return false
        return !(info.packageName == "com.samsung.android.wallpaper.live" && info.serviceName.endsWith(".LayeredWallpaperService"))
    }

    private fun jpeg(bitmap: Bitmap): ByteArray? {
        for (quality in listOf(80, 50, 25)) {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= WallpaperRelay.MAX_BYTES) return out.toByteArray()
        }
        return null
    }

    @SuppressLint("MissingPermission") // Checked by canReadPicture. Some phones refuse anyway.
    private fun picture(): ByteArray? {
        if (!canReadPicture() || isLive()) return null
        try {
            val drawable = manager.drawable ?: return null
            val scale = minOf(1f, MAX_SIDE / maxOf(drawable.intrinsicWidth, drawable.intrinsicHeight, 1))
            val bitmap = drawable.toBitmap(
                (drawable.intrinsicWidth * scale).toInt().coerceAtLeast(1), (drawable.intrinsicHeight * scale).toInt().coerceAtLeast(1),
            )
            return jpeg(bitmap)
        } catch (_: SecurityException) {
            return null
        } finally {
            manager.forgetLoadedWallpaper()
        }
    }

    companion object {
        private const val MAX_SIDE = 1200f
        /** Android 10 has no "All files access", so it only ever shares colours. */
        val pictureSupported = Build.VERSION.SDK_INT >= 30
        fun canReadPicture() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        fun openAccess(context: Context) {
            if (Build.VERSION.SDK_INT < 30) return
            context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null)))
        }
    }
}
