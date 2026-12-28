package app.nearlane.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

/**
 * Makes the phone easy to find. Plays as an alarm, which Android lets through silent mode and, unless the owner
 * has blocked alarms, Do Not Disturb. The alarm volume goes to maximum and is put back afterwards.
 *
 * Android 17 only allows sound from the background while a foreground service runs. [ConnectionService] always is
 * when the Mac can ask. Targeting API 37 will need more: see docs/permissions.md.
 */
class Ringer(private val context: Context, private val onEnded: () -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val vibrator = context.getSystemService(Vibrator::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { stop() }
    /** Whoever unlocks the phone has found it. Also the way to stop it when Nearlane may not show notifications. */
    private val unlocked = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) = stop() }
    private var player: MediaPlayer? = null
    private var volumeBefore: Int? = null
    private val _ringing = MutableStateFlow(false)
    val ringing: StateFlow<Boolean> = _ringing.asStateFlow()

    /** Returns whether the phone is ringing now. */
    @Synchronized fun start(): Boolean {
        if (player == null) {
            player = tones().firstNotNullOfOrNull(::play) ?: return false
            volumeBefore = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            vibrator?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build(),
            )
            context.registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT))
            _ringing.value = true
            showNotification()
        }
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 60_000)
        return true
    }

    @Synchronized fun stop() {
        main.removeCallbacks(timeout)
        val playing = player ?: return
        player = null
        playing.release()
        context.unregisterReceiver(unlocked)
        vibrator?.cancel()
        volumeBefore?.let { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) }
        volumeBefore = null
        notifications.cancel(NOTIFICATION)
        _ringing.value = false
        onEnded()
    }

    /** The owner's alarm sound first. Some phones have none set. */
    private fun tones(): List<Uri> = listOfNotNull(
        RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_ALARM),
        RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE),
        Settings.System.DEFAULT_NOTIFICATION_URI,
    )

    private fun play(tone: Uri): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(context, tone)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            // A missing file, a sound this app may not read, or a broken one. Try the next.
            if (e !is IOException && e !is RuntimeException) throw e
            Log.w("NearlaneRinger", "Could not play a sound: ${e.javaClass.simpleName}")
            player.release()
            null
        }
    }

    private fun showNotification() {
        notifications.createNotificationChannel(
            NotificationChannel("ring", "Ring phone", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shown while your Mac is ringing this phone"
                setSound(null, null)
            },
        )
        val stop = ActionReceiver.intent(context, ActionReceiver.STOP_RINGING)
        notifications.notify(
            NOTIFICATION,
            NotificationCompat.Builder(context, "ring").setSmallIcon(R.drawable.ic_mac)
                .setContentTitle("Your Mac is ringing this phone").setContentText("Tap to stop")
                .setCategory(Notification.CATEGORY_ALARM).setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_MAX).setOngoing(true)
                .setContentIntent(stop).addAction(0, "Stop", stop).build(),
        )
    }

    private companion object { const val NOTIFICATION = 2 }
}
