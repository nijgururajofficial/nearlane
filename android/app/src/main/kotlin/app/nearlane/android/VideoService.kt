package app.nearlane.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.nearlane.core.Event
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import app.nearlane.core.VideoStart
import app.nearlane.core.VideoState

/** What [VideoService] runs: [CameraCapture] or [ScreenCapture]. Used on the main thread only. */
interface Picture {
    fun start()
    fun stop()
    fun keyframe()
    fun setBitrate(share: Double)
}

/** Captures the camera or the screen while the Mac is watching. Its notification shows that it runs and stops it. */
class VideoService : Service(), PhoneVideo.Capture {
    private val main = Handler(Looper.getMainLooper())
    private var picture: Picture? = null
    private var awake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var delivered = false
    private val nothingCame = Runnable { if (!delivered) end(VideoState.FAILED) }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val video = nearlane.video
        val asking = video.state.value as? PhoneVideo.State.Asking
        val consent = intent?.let { IntentCompat.getParcelableExtra(it, CONSENT, Intent::class.java) }
        val screen = consent != null
        try {
            // Required even when there is nothing to do any more, because it was started as a foreground service.
            ServiceCompat.startForeground(this, NOTIFICATION, notification(screen),
                if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                else if (android.os.Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        } catch (e: RuntimeException) {
            // Android refuses when the app is no longer on screen or a permission is gone.
            nearlane.log.add(Event.SERVICE_REFUSED, Key.ERROR of e)
            video.ended(VideoState.FAILED)
            stopSelf()
            return START_NOT_STICKY
        }
        if (asking == null || screen != (asking.source == VideoStart.SCREEN) || picture != null) { if (picture == null) stopSelf(); return START_NOT_STICKY }
        // Before the first picture, because the Mac is told about it first.
        if (!video.started(this)) { stopSelf(); return START_NOT_STICKY }
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nearlane:video").apply { acquire(MAX_MS) }
        wifi = getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nearlane:video")?.apply { acquire() }
        val made = if (consent != null) ScreenCapture(this, consent, ::deliver, ::end) else CameraCapture(this, asking.facing ?: VideoStart.BACK, ::deliver, ::end)
        picture = made
        main.postDelayed(nothingCame, FIRST_PICTURE_MS)
        try { made.start() } catch (e: Exception) {
            nearlane.log.add(Event.VIDEO_ENDED, Key.ERROR of e)
            end(VideoState.FAILED)
        }
        return START_NOT_STICKY
    }

    private fun deliver(data: ByteArray, keyframe: Boolean, turns: Int) {
        delivered = true
        nearlane.videoRelay.frame(data, keyframe, turns)
    }

    /** It ended here. The Mac is told, and [stop] follows. */
    private fun end(reason: String) { nearlane.video.ended(reason) }

    // Called from other threads.
    override fun keyframe() { main.post { picture?.keyframe() } }
    override fun setBitrate(share: Double) { main.post { picture?.setBitrate(share) } }
    override fun setFacing(facing: String) { main.post { (picture as? CameraCapture)?.setFacing(facing) } }
    override fun stop() { main.post { release(); stopSelf() } }

    private fun release() {
        main.removeCallbacks(nothingCame)
        picture?.stop()
        picture = null
        awake?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
    }

    override fun onDestroy() {
        val running = picture != null
        release()
        if (running) end(VideoState.STOPPED)
        super.onDestroy()
    }

    private fun notification(screen: Boolean) = NotificationCompat.Builder(this, CHANNEL)
        .also {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Camera and screen", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while your Mac sees this phone's camera or screen"
                    setShowBadge(false)
                },
            )
        }
        .setSmallIcon(R.drawable.ic_mac)
        .setContentTitle(if (screen) "Your Mac is showing this screen" else "Your Mac is using this phone's camera")
        .setContentText("Tap Stop to end it.")
        .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "Stop", ActionReceiver.intent(this, ActionReceiver.STOP_VIDEO))
        .setOngoing(true).setSilent(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()

    companion object {
        private const val CHANNEL = "video"
        private const val NOTIFICATION = 41
        private const val CONSENT = "consent"
        private const val FIRST_PICTURE_MS = 10_000L
        /** Only a backstop. The lock is released when the stream ends. */
        private const val MAX_MS = 12 * 60 * 60_000L

        /** [consent] is Android's answer for the screen, or null for the camera. Call it from something on screen. */
        fun start(context: Context, consent: Intent?) =
            ContextCompat.startForegroundService(context, Intent(context, VideoService::class.java).putExtra(CONSENT, consent))
    }
}
