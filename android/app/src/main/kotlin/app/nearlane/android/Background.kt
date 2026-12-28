package app.nearlane.android

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.ApplicationExitInfo
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import app.nearlane.core.Event
import app.nearlane.core.EventLog
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits between attempts to connect. Ordinary timers stop while the phone sleeps, so an alarm backs them up. It is
 * the inexact kind, which Android bundles with others and allows about every nine minutes in deep sleep.
 */
class RetryAlarm(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val awake = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nearlane:reconnect").apply { setReferenceCounted(false) }
    private val intent = PendingIntent.getBroadcast(context, 0, Intent(context, Receiver::class.java), PendingIntent.FLAG_IMMUTABLE)
    @Volatile private var waiting: CompletableDeferred<Unit>? = null

    suspend fun sleep(ms: Long) {
        if (awake.isHeld) awake.release()
        val rang = CompletableDeferred<Unit>()
        waiting = rang
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms.coerceAtLeast(60_000), intent)
        try { withTimeoutOrNull(ms) { rang.await() } } finally { waiting = null; alarms.cancel(intent) }
    }

    /** Keeps the processor on long enough for one attempt, including a slow handshake. [sleep] lets go of it sooner. */
    fun stayAwake() = awake.acquire(30_000)

    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val alarm = context.nearlane.retry
            // The app may have been stopped since the alarm was set. Android decides whether it may come back.
            val rang = alarm.waiting ?: return ConnectionService.start(context)
            alarm.stayAwake()
            rang.complete(Unit)
        }
    }
}

/** How likely Android is to stop the connection while the phone is not being used, and whether it already has. */
class BackgroundHealth(private val context: Context, private val log: EventLog) {
    private val prefs = context.getSharedPreferences("background", Context.MODE_PRIVATE)

    enum class Risk { NONE, LIMITED, FORBIDDEN }

    /** Call once when the process starts, before the service does. */
    fun processStarted() {
        val then = prefs.getString("running", null) ?: return
        prefs.edit { remove("running") }
        // A restart or an update also ends the service, and nobody has to fix that.
        if (then != era() || deliberate()) return
        val stops = (recentStops() + System.currentTimeMillis()).takeLast(20)
        prefs.edit { putString("stops", stops.joinToString(",")) }
        log.add(Event.STOPPED_BY_ANDROID, Key.TIMES of stops.size)
    }

    fun serviceStarted() = prefs.edit { putString("running", era()) }
    fun serviceStopped() = prefs.edit { remove("running") }

    /** This boot and this install. */
    private fun era(): String {
        val updated = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        return "${Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)}/$updated"
    }

    /** Whether the person, or a bug of ours, ended the app rather than Android. */
    private fun deliberate(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val last = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return false
        return last.reason in setOf(
            ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        )
    }

    private fun recentStops(): List<Long> {
        val week = System.currentTimeMillis() - 7 * 24 * 3_600_000L
        return prefs.getString("stops", null).orEmpty().split(",").mapNotNull { it.toLongOrNull() }.filter { it > week }
    }

    /** How often Android stopped the connection in the last week, since the settings were last checked. */
    val stops: Int get() = recentStops().count { it > prefs.getLong("checked", 0) }

    val risk: Risk get() = when {
        context.getSystemService(ActivityManager::class.java).isBackgroundRestricted -> Risk.FORBIDDEN
        !context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) -> Risk.LIMITED
        else -> Risk.NONE
    }

    /** Some makers have settings of their own that apps cannot read, so the person can say they are done. */
    val checked: Boolean get() = prefs.contains("checked")
    fun markChecked() = prefs.edit { putLong("checked", System.currentTimeMillis()) }
}

/** What to change so the phone's maker leaves Nearlane running. Sources are in docs/permissions.md. */
class BatteryGuide(val maker: String?, val steps: List<String>) {
    companion object {
        fun forPhone(manufacturer: String = Build.MANUFACTURER): BatteryGuide = when (manufacturer.lowercase()) {
            "samsung" -> BatteryGuide("Samsung", listOf(
                "Tap Open App Info, then Battery, and choose Unrestricted.",
                "Open Settings, Battery, Background usage limits, then Never auto sleeping apps, and add Nearlane.",
            ))
            "xiaomi", "redmi", "poco" -> BatteryGuide("Xiaomi", listOf(
                "Tap Open App Info and turn on Autostart.",
                "Tap Battery saver and choose No restrictions.",
                "Turn off “Pause app activity if unused”.",
            ))
            "oneplus" -> BatteryGuide("OnePlus", listOf(
                "Tap Open App Info, then Battery usage, and turn on “Allow background activity”.",
                "Turn on “Allow auto launch” if it's listed.",
                "In Recent apps, hold Nearlane and tap Lock.",
            ))
            "oppo", "realme" -> BatteryGuide(if (manufacturer.lowercase() == "oppo") "Oppo" else "Realme", listOf(
                "Tap Open App Info, then Battery usage, and turn on “Allow background activity”.",
                "Turn on “Allow auto launch”.",
                "Turn off “Pause app activity if unused”.",
            ))
            "vivo", "iqoo" -> BatteryGuide("Vivo", listOf(
                "Tap Open App Info, then Battery, and allow high background power use or choose Unrestricted.",
                "Open Settings, Apps, Autostart, and turn on Nearlane.",
            ))
            "google" -> BatteryGuide("Pixel", listOf(
                "Tap Open App Info, then App battery usage.",
                "Tap “Allow background usage” and choose Unrestricted.",
            ))
            else -> BatteryGuide(null, listOf("Tap Open App Info, then Battery, and choose Unrestricted."))
        }
    }
}
