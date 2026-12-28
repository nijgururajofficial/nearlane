package app.nearlane.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import app.nearlane.core.Link
import app.nearlane.core.SendResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** "Send to Mac" in the share sheet and the text selection menu, and Send Clipboard in the connection notification. */
class SendActivity : ComponentActivity() {
    private var problem by mutableStateOf<String?>(null)
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val paired = nearlane.link.state.value.trust.mac != null
        setContent {
            NearlaneTheme(Appearance.saved(this)) {
                val problem = problem
                AlertDialog(
                    onDismissRequest = ::finish,
                    title = { Title(if (problem == null) "Sending to your Mac…" else "Not sent") },
                    text = problem?.let { { Text(it.removePrefix("Not sent. ")) } },
                    confirmButton = { if (problem != null && paired) Pill("Try Again", ::send, kind = Kind.PRIMARY) },
                    dismissButton = { Pill(if (problem == null) "Cancel" else "Close", ::finish) },
                )
            }
        }
        // The clipboard can only be read once this window has focus.
        if (intent.action != SEND_CLIPBOARD) send()
    }

    /** The dialog is its own window, so watch the whole activity for focus. */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        if (isTopResumedActivity && intent.action == SEND_CLIPBOARD && job == null) window.decorView.post { send() }
    }

    private fun send() {
        problem = null
        job?.cancel()
        job = lifecycleScope.launch {
            val app = nearlane
            if (app.link.state.value.trust.mac == null) { problem = "Pair this phone with a Mac in Nearlane first."; return@launch }
            ConnectionService.start(this@SendActivity)
            val connected = withTimeoutOrNull(8_000) { app.link.state.first { it.link is Link.Connected } } != null
            val message = when {
                !connected -> LinkText.of(app.link.state.value).run { listOfNotNull("Not sent. $title.", detail).joinToString(" ") }
                intent.action == SEND_CLIPBOARD -> app.clipboard.sendNow()
                sharedFiles().isNotEmpty() -> sendFiles(sharedFiles())
                else -> {
                    val text = sharedText()
                    if (text.isNullOrBlank()) "Not sent. There was no text to send."
                    else PhoneClipboard.describe(app.tools.share(text), SENT)
                }
            }
            if (message in setOf(SENT, SENDING, "Copied to your Mac")) {
                Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                finish()
            } else problem = message
        }
    }

    private fun sharedFiles(): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
        else -> emptyList()
    }

    /** Opens the files while this screen still has permission to read them. The rest happens in the background. */
    private suspend fun sendFiles(uris: List<Uri>): String {
        val opened = withContext(Dispatchers.IO) { uris.mapNotNull { SharedFile.open(this@SendActivity, it) } }
        opened.forEach { nearlane.files.send(it) }
        if (opened.isEmpty()) return "Not sent. The app you shared from didn't let Nearlane read the file."
        val unread = uris.size - opened.size
        if (unread > 0) Toast.makeText(nearlane, "Couldn't read $unread of ${uris.size} files. Sending the rest.", Toast.LENGTH_LONG).show()
        return SENDING
    }

    private fun sharedText(): String? = when (intent.action) {
        Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
        else -> null
    }?.toString()

    companion object {
        private const val SENT = "Sent to your Mac"
        private const val SENDING = "Sending to your Mac"
        const val SEND_CLIPBOARD = "app.nearlane.android.SEND_CLIPBOARD"
        fun clipboard(context: Context): Intent = Intent(context, SendActivity::class.java).setAction(SEND_CLIPBOARD)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
