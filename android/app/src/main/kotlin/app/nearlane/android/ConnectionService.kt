package app.nearlane.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.nearlane.core.Event
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import app.nearlane.core.Link
import app.nearlane.core.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps the connection alive while the app is closed. Runs only while there is a Mac to talk to. */
class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var discovery: Discovery
    private lateinit var status: PhoneStatus
    /** Everything below [onCreate]'s first step has run, so there is something to undo. */
    private var running = false

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val link = nearlane.link
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Connection", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Nearlane keeps your phone connected to your Mac"
                setShowBadge(false)
            },
        )
        try {
            ServiceCompat.startForeground(this, NOTIFICATION, notification(link.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) {
            // Android can change its mind between allowing the service and letting it stay. Opening the app starts it again.
            nearlane.log.add(Event.SERVICE_REFUSED, Key.ERROR of e)
            return stopSelf()
        }
        running = true

        nearlane.background.serviceStarted()
        nearlane.log.add(Event.SERVICE_STARTED)

        discovery = Discovery(this, nearlane.log, link::onDiscovered, link::onLost)
        nearlane.network.onChange = {
            link.onNetworkChanged()
            // Discovery sticks to the network it started on.
            discovery.restart()
        }
        // Looking for the Mac uses the radio, so stop once it has been found.
        scope.launch {
            link.state.map { it.link is Link.Connected || it.trust.mac == null && it.trust.owedUnpair.isEmpty() }.distinctUntilChanged().collectLatest { found ->
                if (found) return@collectLatest discovery.stop()
                discovery.start()
                var since = 0
                while (true) {
                    delay(30_000)
                    since += 30
                    if (discovery.failing || since >= 5 * 60) { since = 0; discovery.restart() }
                }
            }
        }
        status = PhoneStatus(this, nearlane.network, nearlane.tools::setStatus).also { it.start() }
        nearlane.network.onKind = status::refresh
        screen(getSystemService(PowerManager::class.java).isInteractive)
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) })
        // Signal and storage have no useful broadcast.
        // Nobody needs them to the minute while the phone lies in a pocket.
        scope.launch { while (true) { delay(if (link.idle) 5 * 60_000 else 30_000); status.refresh() } }
        scope.launch { link.run() }
        scope.launch {
            var first = true
            combine(link.state, nearlane.access.state) { state, access -> state to describe(state, access) }.distinctUntilChangedBy { it.second }.collectLatest { (state, _) ->
                // Most gaps are over within seconds. Changing back and forth would only draw the eye.
                if (!first && state.link !is Link.Connected && state.trust.mac != null) delay(10_000)
                first = false
                // Once there is nothing left to do the service is stopping, and an update would outlive it.
                if (state.trust.mac != null || state.trust.owedUnpair.isNotEmpty()) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
                }
            }
        }
        scope.launch {
            link.state.map { it.trust }.distinctUntilChanged().collectLatest { trust ->
                if (trust.mac != null) return@collectLatest
                // Give an unreachable Mac a minute to hear about the unpairing. It stays owed after that.
                if (trust.owedUnpair.isNotEmpty()) delay(60_000)
                stopSelf()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        // Opening the app comes through here. Post again in case notifications have been allowed since.
        val state = nearlane.link.state.value
        nearlane.link.nudge()
        if (state.trust.mac != null) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state))
        return START_STICKY
    }

    override fun onDestroy() {
        if (!running) { scope.cancel(); return super.onDestroy() }
        nearlane.background.serviceStopped()
        nearlane.log.add(Event.SERVICE_STOPPED)
        unregisterReceiver(screenReceiver)
        nearlane.network.onChange = null
        nearlane.network.onKind = null
        discovery.stop()
        status.stop()
        nearlane.ringer.stop()
        scope.cancel()
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        super.onDestroy()
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) { nearlane.link.nudge(); return }
            screen(intent.action == Intent.ACTION_SCREEN_ON)
            status.refresh()
        }
    }

    /** With the screen off, both sides write less often. When it comes on, find out whether the connection survived. */
    private fun screen(on: Boolean) {
        val link = nearlane.link
        link.idle = !on
        if (!on) return
        link.nudge()
        discovery.restart()
    }

    private fun describe(state: LinkState, access: Access): Pair<String, String?> {
        val text = LinkText.of(state)
        val broken = state.link is Link.Connected && (access == Access.REVOKED || access == Access.STUCK)
        return text.title to if (broken) "Your Mac isn't getting notifications. Tap to fix it." else text.detail
    }

    private fun notification(state: LinkState): Notification = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_mac)
        .setContentTitle(describe(state, nearlane.access.state.value).first)
        .setContentText(describe(state, nearlane.access.state.value).second)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .setOngoing(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .apply {
            if (state.link is Link.Connected) addAction(0, "Send Clipboard", PendingIntent.getActivity(
                this@ConnectionService, 1, SendActivity.clipboard(this@ConnectionService), PendingIntent.FLAG_IMMUTABLE))
        }
        .build()

    companion object {
        private const val CHANNEL = "connection"
        private const val NOTIFICATION = 1

        /** Starts the service if there is anything for it to do. */
        fun start(context: Context) {
            val trust = context.nearlane.link.state.value.trust
            if (trust.mac == null && trust.owedUnpair.isEmpty()) return
            try {
                ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
            } catch (e: IllegalStateException) {
                // Android refuses background starts in some states. Opening the app starts it again.
                context.nearlane.log.add(Event.SERVICE_REFUSED, Key.ERROR of e)
            }
        }
    }
}

/** Reconnects after the phone restarts or the app updates. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) ConnectionService.start(context)
    }
}
