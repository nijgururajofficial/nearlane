package app.nearlane.android

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import app.nearlane.core.SoundState
import kotlinx.coroutines.delay

/**
 * The phone's sound, vibrate and silent setting and Do Not Disturb.
 *
 * Android lets an app with notification access change both, so this needs no permission of its own.
 */
class PhoneSound(private val context: Context, private val report: (SoundState) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val receiver = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) = refresh() }

    /** The bound listener, while there is one. */
    @Volatile var listener: NotificationListenerService? = null
        set(value) { field = value; refresh() }

    fun start() {
        context.registerReceiver(receiver, IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION).apply {
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        })
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.MODE_RINGER), false,
            object : ContentObserver(Handler(Looper.getMainLooper())) { override fun onChange(selfChange: Boolean) = refresh() },
        )
        refresh()
    }

    fun refresh() { if (!changing) report(state()) }

    /** Steps on the way to what was asked for are not worth reporting. */
    @Volatile private var changing = false

    private fun state() = SoundState(
        mode = MODES.entries.firstOrNull { it.value == ringer() }?.key ?: "sound",
        doNotDisturb = quiet(),
        canChange = listener != null,
    )

    private fun quiet() = notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL

    /** While Do Not Disturb is on, stock Android tells apps the phone is silent. The real choice is in its settings. */
    private fun ringer(): Int =
        if (quiet()) Settings.Global.getInt(context.contentResolver, Settings.Global.MODE_RINGER, audio.ringerMode) else audio.ringerMode

    /** Do Not Disturb is on only because stock Android switches it on with silent. */
    private var quietFromSilent = false

    /**
     * They are separate controls on the Mac, but stock Android tangles them:
     * - Choosing silent switches Do Not Disturb on, and nothing can switch it off again while silent.
     * - Choosing another sound mode switches it off, so it is put back if it was on for its own sake.
     * - Since Android 15 an app's Do Not Disturb request only affects its own rule. What the owner switched on goes off
     *   by choosing the sound mode afresh.
     */
    suspend fun set(mode: String?, doNotDisturb: Boolean?): SoundState {
        val listener = listener ?: return state()
        val ringerBefore = ringer()
        val filterBefore = notifications.currentInterruptionFilter
        val ringer = MODES[mode] ?: ringerBefore
        val wantQuiet = doNotDisturb ?: (quiet() && !quietFromSilent)
        val silent = AudioManager.RINGER_MODE_SILENT
        changing = true
        try {
            if (quiet() && (!wantQuiet || ringer != ringerBefore)) {
                listener.requestInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                settle(6) { !quiet() }
            }
            if (ringer != silent) {
                if (audio.ringerMode != ringer) audio.ringerMode = ringer
                settle { audio.ringerMode == ringer }
            } else if (ringerBefore != silent) {
                // From vibrate, stock Android would treat silent as vibrate with Do Not Disturb.
                audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
                audio.ringerMode = silent
                // Phones that keep the two apart never get there.
                settle(10) { quiet() }
            }
            if (wantQuiet != quiet()) {
                listener.requestInterruptionFilter(
                    if (!wantQuiet) NotificationManager.INTERRUPTION_FILTER_ALL
                    else if (filterBefore > NotificationManager.INTERRUPTION_FILTER_ALL) filterBefore
                    else NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                )
                settle(10) { wantQuiet == quiet() }
            }
            // With Do Not Disturb on, the setting read back is saved half a second late.
            settle { ringer() == ringer }
            quietFromSilent = !wantQuiet && quiet() && ringer == silent
        } catch (_: SecurityException) { Log.w("NearlaneSound", "Android refused a sound change") } finally { changing = false }
        return state().also(report)
    }

    /** Android applies these changes a moment after accepting them. */
    private suspend fun settle(tries: Int = 20, done: () -> Boolean) { repeat(tries) { if (done()) return; delay(50) } }

    private companion object {
        val MODES = mapOf(
            "sound" to AudioManager.RINGER_MODE_NORMAL, "vibrate" to AudioManager.RINGER_MODE_VIBRATE, "silent" to AudioManager.RINGER_MODE_SILENT,
        )
    }
}
