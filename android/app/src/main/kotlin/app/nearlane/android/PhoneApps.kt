package app.nearlane.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import app.nearlane.core.AppCatalog
import app.nearlane.core.AppInfo
import app.nearlane.core.base64Url
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Collectors

/** App names, and icons as small PNGs addressed by hash so the Mac fetches each one once. */
class PhoneApps(private val context: Context) : AppCatalog {
    private val packages = context.packageManager
    private val hashes = ConcurrentHashMap<String, String>()
    private val pngs = ConcurrentHashMap<String, ByteArray>()

    /** The apps with a home screen icon. Android doesn't show Nearlane the others. */
    override fun list(): List<AppInfo> =
        packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.distinct().filter { it != context.packageName }.take(MAX)
            // Drawing icons is most of the work.
            .parallelStream().map { AppInfo(it, name(it), iconHash(it)) }.collect(Collectors.toList())

    override fun name(packageName: String): String = try {
        packages.getApplicationInfo(packageName, 0).loadLabel(packages).toString().take(80)
    } catch (_: PackageManager.NameNotFoundException) { packageName }

    override fun icon(hash: String) = pngs[hash]

    fun iconHash(packageName: String): String? = hashes[packageName] ?: try {
        val bitmap = packages.getApplicationIcon(packageName).toBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(png).base64Url()
        pngs[hash] = png
        hashes[packageName] = hash
        hash
    } catch (_: PackageManager.NameNotFoundException) { null }

    private companion object { const val MAX = 1_000 }
}
