package app.nearlane.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import app.nearlane.core.ActionStatus
import app.nearlane.core.NotificationActionInfo
import app.nearlane.core.NotificationPosted
import app.nearlane.core.NotificationSource
import java.util.concurrent.Executors

/**
 * Android binds this while notification access is on. It passes notifications to the relay, which applies muting.
 * Never log anything taken from a notification here, only package names and error types.
 */
class NotificationListener : NotificationListenerService(), NotificationSource {
    /** One thread, so notifications reach the Mac in the order Android reported them. */
    private val worker = Executors.newSingleThreadExecutor()
    private val relay get() = nearlane.notifications

    override fun onListenerConnected() {
        relay.source = this
        nearlane.sound.listener = this
        nearlane.access.onListenerConnected()
        run {
            val ranking = currentRanking
            relay.reset(activeNotifications.orEmpty().mapNotNull { read(it, ranking) })
        }
    }

    override fun onListenerDisconnected() {
        if (relay.source !== this) return // A newer listener has already taken over.
        relay.source = null
        nearlane.sound.listener = null
        nearlane.access.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, ranking: RankingMap) {
        // The phone is awake now and has something to pass on, which makes this the best moment to look for the Mac.
        if (sbn.packageName != packageName && nearlane.link.nudge(gapMs = 60_000)) nearlane.retry.stayAwake()
        run { read(sbn, ranking)?.let(relay::posted) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = run { relay.removed(sbn.key) }

    override fun onDestroy() {
        onListenerDisconnected()
        worker.shutdown()
        super.onDestroy()
    }

    private fun run(work: () -> Unit) {
        if (worker.isShutdown) return
        worker.execute {
            try { work() } catch (e: RuntimeException) { Log.w(TAG, "Skipped a notification: ${e.javaClass.simpleName}") }
        }
    }

    // Reading

    private fun read(sbn: StatusBarNotification, ranking: RankingMap?): NotificationPosted? {
        val n = sbn.notification
        val skip = sbn.packageName == packageName || !sbn.isClearable ||
            // Work profile and secure folder apps stay on the phone.
            sbn.user != Process.myUserHandle() ||
            n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY) != 0 ||
            n.category in setOf(Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SERVICE, Notification.CATEGORY_PROGRESS)
        if (skip) return null

        val extras = n.extras
        var title = extras.text(Notification.EXTRA_TITLE)
        var text = extras.text(Notification.EXTRA_BIG_TEXT) ?: extras.text(Notification.EXTRA_TEXT)
        var fromMe = false
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)?.let { style ->
            val last = style.messages.lastOrNull() ?: return@let
            val sender = last.person?.name?.toString()
            fromMe = last.person == null
            title = style.conversationTitle?.toString() ?: sender ?: title
            text = last.text?.toString()?.let {
                if (fromMe) "You: $it" else if (style.isGroupConversation && sender != null) "$sender: $it" else it
            } ?: text
        }
        if (title.isNullOrBlank() && text.isNullOrBlank()) return null

        val rank = Ranking().takeIf { ranking?.getRanking(sbn.key, it) == true }
        val quiet = fromMe || rank != null && (rank.importance < NotificationManager.IMPORTANCE_DEFAULT || !rank.matchesInterruptionFilter())
        return NotificationPosted(
            key = sbn.key, app = nearlane.apps.name(sbn.packageName), packageName = sbn.packageName,
            title = title?.take(200), text = text?.take(4_000), postedAt = sbn.postTime, silent = quiet,
            icon = nearlane.apps.iconHash(sbn.packageName),
            actions = actions(n).map { (id, action) -> NotificationActionInfo(id, action.title.toString().take(60), action.replyInput() != null) },
        )
    }

    private fun Bundle.text(key: String) = getCharSequence(key)?.toString()

    /** Actions that make sense from the Mac, with an id that changes if the app rearranges them. */
    private fun actions(n: Notification): List<Pair<String, Notification.Action>> {
        val own = n.actions.orEmpty().toList()
        // Some messaging apps expose reply only to watches.
        val watch = if (own.any { it.replyInput() != null }) emptyList()
            else Notification.WearableExtender(n).actions.filter { it.replyInput() != null }
        return (own + watch).mapIndexedNotNull { i, action ->
            val usable = action.actionIntent != null && !action.title.isNullOrBlank() && !action.isContextual &&
                // Never get around the phone's lock screen, and skip actions that only open a screen on the phone.
                (Build.VERSION.SDK_INT < 31 || !action.isAuthenticationRequired && !action.actionIntent.isActivity) &&
                // Input we cannot provide, such as a fixed list of choices.
                (action.remoteInputs.isNullOrEmpty() || action.replyInput() != null)
            if (usable) "$i.${Integer.toHexString(action.title.toString().hashCode())}" to action else null
        }.take(4)
    }

    private fun Notification.Action.replyInput(): RemoteInput? = remoteInputs?.firstOrNull { it.allowFreeFormInput }

    // Acting

    override fun dismiss(key: String) = cancelNotification(key)

    override fun act(key: String, action: String, text: String?): ActionStatus {
        val n = getActiveNotifications(arrayOf(key))?.firstOrNull()?.notification ?: return ActionStatus.GONE
        val target = actions(n).firstOrNull { it.first == action }?.second ?: return ActionStatus.GONE
        return try {
            val input = target.replyInput()
            if (input == null) {
                target.actionIntent.send()
            } else {
                if (text.isNullOrBlank()) return ActionStatus.FAILED
                val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                RemoteInput.addResultsToIntent(target.remoteInputs, fill, Bundle().apply { putCharSequence(input.resultKey, text) })
                RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT)
                target.actionIntent.send(this, 0, fill)
            }
            ActionStatus.DONE
        } catch (_: PendingIntent.CanceledException) { ActionStatus.GONE }
    }

    companion object {
        private const val TAG = "NearlaneListener"
        fun component(context: Context) = ComponentName(context, NotificationListener::class.java)
    }
}
