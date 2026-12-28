package app.nearlane.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.nearlane.core.Event
import app.nearlane.core.EventLog
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import app.nearlane.core.VideoRelay
import app.nearlane.core.VideoSource
import app.nearlane.core.VideoStart
import app.nearlane.core.VideoState
import app.nearlane.core.VideoTouch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * This phone's camera or screen on the Mac. Nothing starts without a tap here: a request from the Mac only shows a
 * question, in [VideoActivity]. [VideoService] does the capturing once the answer is yes.
 */
class PhoneVideo(private val context: Context, private val relay: VideoRelay, private val log: EventLog, private val scope: CoroutineScope) : VideoSource {
    sealed interface State {
        data object Off : State
        /** Waiting for whoever holds the phone. [offered] when they started it themselves, so there is nothing left to ask. */
        data class Asking(val source: String, val facing: String?, val offered: Boolean) : State
        data class Live(val source: String, val facing: String?) : State
    }

    /** The part of [VideoService] that is running. */
    interface Capture {
        fun keyframe()
        fun setBitrate(share: Double)
        fun setFacing(facing: String)
        fun stop()
    }

    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()
    private var capture: Capture? = null
    private var timer: Job? = null
    /** What someone tapped here a moment ago. The Mac's request for the same thing needs no second question. */
    private var offered: String? = null
    /** The app is in front and shows the question itself. */
    @Volatile var onScreen = false

    init {
        // It can be turned on or off while the Mac is watching.
        scope.launch { PhoneControl.running.collect { controlChanged() } }
    }

    // From the Mac

    @Synchronized override fun start(ask: VideoStart): VideoState {
        val live = _state.value as? State.Live
        if (live != null && live.source == ask.source) {
            val facing = ask.facing ?: live.facing
            if (facing != null && facing != live.facing) { _state.value = live.copy(facing = facing); capture?.setFacing(facing) }
            capture?.keyframe()
            return VideoState(ask.source, VideoState.LIVE, facing = facing, control = control(ask.source))
        }
        end()
        val facing = if (ask.source == VideoStart.CAMERA) ask.facing ?: VideoStart.BACK else null
        val asking = State.Asking(ask.source, facing, offered == ask.source)
        offered = null
        _state.value = asking
        if (!onScreen) notify(asking)
        timer = scope.launch { delay(ANSWER_MS); refuse(VideoState.NO_ANSWER) }
        return VideoState(ask.source, VideoState.WAITING, facing = facing)
    }

    /** The Mac stopped it or is gone, so there is nobody to tell. */
    @Synchronized override fun stop() = end()

    @Synchronized override fun keyframe() { capture?.keyframe() }
    @Synchronized override fun setBitrate(share: Double) { capture?.setBitrate(share) }

    override fun touch(touch: VideoTouch) { controller()?.touch(touch) }
    override fun type(text: String) { controller()?.type(text) }
    override fun press(key: String) { controller()?.press(key) }

    /** Only while the screen is on the Mac, so nobody operates what they can't see. */
    private fun controller() = PhoneControl.running.value.takeIf { (_state.value as? State.Live)?.source == VideoStart.SCREEN }
    private fun control(source: String) = if (source == VideoStart.SCREEN) PhoneControl.running.value != null else null

    @Synchronized private fun controlChanged() {
        val live = _state.value as? State.Live ?: return
        if (live.source == VideoStart.SCREEN) relay.update(VideoState(live.source, VideoState.LIVE, control = control(live.source)))
    }

    // From this phone

    /** Asks the Mac to show the camera or the screen. Returns false when it doesn't answer. */
    suspend fun offer(source: String): Boolean {
        synchronized(this) { offered = source }
        if (!relay.offer(source)) return false
        repeat(50) {
            if (_state.value != State.Off) return true
            delay(100)
        }
        synchronized(this) { offered = null }
        return false
    }

    /** The person said no, or Android did. */
    @Synchronized fun refuse(reason: String) {
        val asking = _state.value as? State.Asking ?: return
        end()
        relay.setState(VideoState(asking.source, VideoState.ENDED, reason, asking.facing))
    }

    /** [VideoService] is about to deliver pictures. False when nobody wants them any more. */
    @Synchronized fun started(running: Capture): Boolean {
        val asking = _state.value as? State.Asking ?: return false
        timer?.cancel()
        notifications.cancel(NOTIFICATION)
        capture = running
        _state.value = State.Live(asking.source, asking.facing)
        log.add(Event.VIDEO_STARTED, Key.STATE of if (asking.source == VideoStart.CAMERA) Kind.CAMERA else Kind.SCREEN)
        relay.setState(VideoState(asking.source, VideoState.LIVE, facing = asking.facing, control = control(asking.source)))
        return true
    }

    /** Stopped on this phone, or it broke. */
    @Synchronized fun ended(reason: String) {
        when (val now = _state.value) {
            is State.Live -> { end(); relay.setState(VideoState(now.source, VideoState.ENDED, reason, now.facing)) }
            is State.Asking -> refuse(reason)
            State.Off -> Unit
        }
    }

    private enum class Kind { CAMERA, SCREEN }

    private fun end() {
        timer?.cancel()
        notifications.cancel(NOTIFICATION)
        if (_state.value is State.Live) { log.add(Event.VIDEO_ENDED); PhoneControl.running.value?.letGo() }
        // First, so that the service stopping does not come back here.
        _state.value = State.Off
        capture?.stop()
        capture = null
    }

    private fun notify(asking: State.Asking) {
        notifications.createNotificationChannel(
            NotificationChannel("video_ask", "Camera and screen requests", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Shown when your Mac asks for this phone's camera or screen"
            },
        )
        val camera = asking.source == VideoStart.CAMERA
        val open = PendingIntent.getActivity(context, 3, VideoActivity.intent(context), PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(
            NOTIFICATION,
            NotificationCompat.Builder(context, "video_ask").setSmallIcon(R.drawable.ic_mac)
                .setContentTitle(if (camera) "Use this phone as a camera?" else "Show this screen on your Mac?")
                .setContentText("Your Mac is asking. Tap to choose.")
                .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL)
                .setTimeoutAfter(ANSWER_MS).setAutoCancel(true).setContentIntent(open).build(),
        )
    }

    private companion object {
        const val NOTIFICATION = 40
        const val ANSWER_MS = 60_000L
    }
}
