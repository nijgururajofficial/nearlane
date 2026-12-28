package app.nearlane.android

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import app.nearlane.core.VideoState
import app.nearlane.core.SendResult
import app.nearlane.core.ToolRelay
import app.nearlane.core.firstWebLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

data class ReceivedText(val id: Int, val text: String) { val link = firstWebLink(text) }

/** Links and text sent from the Mac. Shown as notifications and in the app. Kept in memory only. */
class ReceivedTexts(private val context: Context) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var nextId = 100
    private val _items = MutableStateFlow(emptyList<ReceivedText>())
    val items: StateFlow<List<ReceivedText>> = _items.asStateFlow()

    init {
        // Buttons on notifications from an earlier run would have nothing to act on.
        notifications.activeNotifications.filter { it.notification.channelId == "received" || it.notification.channelId == "ring" }
            .forEach { notifications.cancel(it.id) }
    }

    @Synchronized fun add(text: String) {
        val item = ReceivedText(nextId++, text)
        _items.update { (listOf(item) + it).take(20) }
        notifications.createNotificationChannel(
            NotificationChannel("received", "Links and text from your Mac", NotificationManager.IMPORTANCE_HIGH),
        )
        val builder = NotificationCompat.Builder(context, "received").setSmallIcon(R.drawable.ic_mac)
            .setContentTitle(if (item.link != null) "Link from your Mac" else "Text from your Mac")
            .setContentText(text.take(300)).setStyle(NotificationCompat.BigTextStyle().bigText(text.take(2_000)))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true).setDeleteIntent(ActionReceiver.intent(context, ActionReceiver.DISMISS, item.id))
        val open = Intent(context, OpenLinkActivity::class.java).putExtra(ActionReceiver.ID, item.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (item.link != null) {
            val pending = PendingIntent.getActivity(context, item.id, open, PendingIntent.FLAG_IMMUTABLE)
            builder.setContentIntent(pending).addAction(0, "Open", pending)
        } else {
            builder.setContentIntent(PendingIntent.getActivity(context, item.id, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        }
        builder.addAction(0, "Copy", ActionReceiver.intent(context, ActionReceiver.COPY, item.id))
            .addAction(0, "Dismiss", ActionReceiver.intent(context, ActionReceiver.DISMISS, item.id))
        notifications.notify(item.id, builder.build())
    }

    fun find(id: Int) = items.value.firstOrNull { it.id == id }

    fun dismiss(id: Int) {
        notifications.cancel(id)
        _items.update { list -> list.filter { it.id != id } }
    }

    fun copy(id: Int) {
        val item = find(id) ?: return
        context.nearlane.clipboard.copyFromMac(item.text)
        dismiss(id)
    }

    /** Needs an activity, because Android blocks opening apps from the background. */
    fun open(from: Activity, id: Int) {
        val link = find(id)?.link
        try {
            // The scheme was checked when the text arrived.
            if (link != null) from.startActivity(Intent(Intent.ACTION_VIEW, link.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            dismiss(id)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app can open this link", Toast.LENGTH_LONG).show()
        }
    }
}

/** Opens a link from its notification, then disappears. */
class OpenLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nearlane.received.open(this, intent.getIntExtra(ActionReceiver.ID, 0))
        finish()
    }
}

/** Buttons on Nearlane's own notifications. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(ID, 0)
        when (intent.action) {
            STOP_RINGING -> context.nearlane.ringer.stop()
            STOP_VIDEO -> context.nearlane.video.ended(VideoState.STOPPED)
            COPY -> context.nearlane.received.copy(id)
            DISMISS -> context.nearlane.received.dismiss(id)
            CANCEL_FILE -> file(intent)?.let(context.nearlane.files::cancel)
            RETRY_FILE -> file(intent)?.let(context.nearlane.files::retry)
        }
    }

    companion object {
        const val STOP_RINGING = "stop_ringing"
        const val STOP_VIDEO = "stop_video"
        const val COPY = "copy"
        const val DISMISS = "dismiss"
        const val CANCEL_FILE = "cancel_file"
        const val RETRY_FILE = "retry_file"
        const val ID = "id"
        private fun file(intent: Intent) = intent.getStringExtra(ID)?.let(UUID::fromString)
        fun file(context: Context, action: String, id: UUID): PendingIntent = PendingIntent.getBroadcast(
            context, id.hashCode(), Intent(context, ActionReceiver::class.java).setAction(action).putExtra(ID, id.toString()), PendingIntent.FLAG_IMMUTABLE,
        )
        fun intent(context: Context, action: String, id: Int = 0): PendingIntent = PendingIntent.getBroadcast(
            context, id, Intent(context, ActionReceiver::class.java).setAction(action).putExtra(ID, id), PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/**
 * The phone's clipboard. Any app may write it, but Android lets only the app on screen read it, so text goes to the
 * Mac when Nearlane is opened or when someone asks for it.
 */
class PhoneClipboard(private val context: Context, private val relay: ToolRelay) {
    private val manager = context.getSystemService(ClipboardManager::class.java)

    /** Text the Mac sent, already known to the relay. */
    fun set(text: String) = manager.setPrimaryClip(ClipData.newPlainText(FROM_MAC, text))

    fun copyFromMac(text: String) {
        relay.noteCopied(text)
        set(text)
        // Android 13 shows its own confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    /** Sends a recent copy when Nearlane comes to the front. An old one would replace whatever the Mac has now. */
    suspend fun syncIfRecent() {
        val about = manager.primaryClipDescription ?: return
        // The relay forgets what it received when the app restarts. The label does not.
        if (about.label == FROM_MAC) return
        val age = System.currentTimeMillis() - about.timestamp
        if (relay.clipboardPaused.value || age !in 0..RECENT_MS || isSensitive(about)) return
        read()?.let { relay.sendClipboard(it, asked = false) }
    }

    /** Sends the clipboard because someone asked, and says how it went. Call while on screen. */
    suspend fun sendNow(): String {
        val about = manager.primaryClipDescription ?: return "The clipboard is empty"
        if (isSensitive(about)) return "Not sent. This was marked as sensitive, like a password."
        val text = read() ?: return "The clipboard has no text"
        return describe(relay.sendClipboard(text, asked = true), "Copied to your Mac")
    }

    private fun read(): String? = manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.takeIf { it.isNotEmpty() }

    /** Password managers set this. The constant is from API 33, and older versions carry the same key. */
    private fun isSensitive(about: ClipDescription) = about.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true

    companion object {
        private const val FROM_MAC = "From your Mac"
        private const val RECENT_MS = 2 * 60_000L

        fun describe(result: SendResult, sent: String) = when (result) {
            SendResult.SENT, SendResult.UNCHANGED -> sent
            SendResult.PAUSED -> "Not sent. Clipboard sync is paused on your Mac."
            SendResult.NOT_CONNECTED -> "Not sent. Your Mac didn't answer."
            SendResult.REFUSED -> "Not sent. Your Mac didn't accept it. Try again in a moment."
            SendResult.UNSUITABLE -> "Not sent. The text is too long."
        }
    }
}
