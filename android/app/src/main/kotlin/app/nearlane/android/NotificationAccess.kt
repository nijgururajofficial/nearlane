package app.nearlane.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import app.nearlane.core.Event
import app.nearlane.core.EventLog
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Access {
    /** Never turned on. */
    OFF,
    /** Was on, and somebody or something turned it off. */
    REVOKED,
    /** On in settings, and Android has not started the listener yet. */
    STARTING,
    /** On in settings, but Android is not delivering anything. */
    STUCK,
    ON,
}

/** Watches the notification access switch, which can change at any time outside the app. */
class NotificationAccess(private val context: Context, private val log: EventLog, private val onLost: () -> Unit) {
    private val prefs = context.getSharedPreferences("access", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    /** Only the listener changes this. It can connect before the setting reads as on. */
    private var bound = false
    private val _state = MutableStateFlow(Access.OFF)
    val state: StateFlow<Access> = _state.asStateFlow()
    private val giveUp = Runnable { if (_state.value == Access.STARTING) { _state.value = Access.STUCK; onLost() } }

    init {
        context.contentResolver.registerContentObserver(
            Settings.Secure.getUriFor("enabled_notification_listeners"), false,
            object : ContentObserver(main) { override fun onChange(selfChange: Boolean) = refresh() },
        )
        refresh()
    }

    fun onListenerConnected() { bound = true; refresh() }
    fun onListenerDisconnected() { bound = false; refresh() }

    /** Call on the main thread. */
    fun refresh() {
        val granted = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
        val next = when {
            !granted -> if (prefs.getBoolean("was_on", false)) Access.REVOKED else Access.OFF
            bound -> Access.ON
            _state.value == Access.STUCK -> Access.STUCK
            else -> Access.STARTING
        }
        if (next != Access.STARTING) main.removeCallbacks(giveUp)
        when (next) {
            Access.OFF, Access.REVOKED -> onLost()
            Access.ON -> prefs.edit { putBoolean("was_on", true) }
            Access.STARTING -> if (_state.value != Access.STARTING) {
                // Android can leave the listener unbound after an update or a crash. Ask for it back.
                NotificationListenerService.requestRebind(NotificationListener.component(context))
                main.postDelayed(giveUp, 10_000)
            }
            Access.STUCK -> Unit
        }
        if (_state.value != next) log.add(Event.NOTIFICATION_ACCESS, Key.STATE of next)
        _state.value = next
    }

    companion object {
        /** Opens Nearlane's own notification access page, or the list of apps on Android 10. */
        fun openSettings(context: Context) {
            val list = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            if (Build.VERSION.SDK_INT < 30) return context.startActivity(list)
            try {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, NotificationListener.component(context).flattenToString(),
                    ),
                )
            } catch (_: ActivityNotFoundException) { context.startActivity(list) }
        }

        fun openAppInfo(context: Context) = context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
        )
    }
}
