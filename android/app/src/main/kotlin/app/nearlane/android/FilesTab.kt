package app.nearlane.android

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearlane.core.Transfer
import app.nearlane.core.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Opens a picker and sends what is chosen. */
@Composable
fun rememberFilePicker(): () -> Unit {
    val app = LocalContext.current.nearlane
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        app.scope.launch {
            val failed = uris.count { uri -> SharedFile.open(app, uri)?.let(app.files::send) == null }
            if (failed > 0) withContext(Dispatchers.Main) { Toast.makeText(app, "Couldn't read $failed of the files", Toast.LENGTH_LONG).show() }
        }
    }
    return { picker.launch(arrayOf("*/*")) }
}

@Composable
fun FilesTab(connected: Boolean) {
    val files = LocalContext.current.nearlane.files
    val transfers by files.transfers.collectAsStateWithLifecycle()
    val pick = rememberFilePicker()
    LaneCard {
        CardTitle("Send to your Mac", LaneIcons.Send)
        Quiet("Or tap Share in any app, then Send to Mac. Files from your Mac are saved in Downloads/Nearlane.")
        Pill("Choose Files", pick, Modifier.fillMaxWidth(), Kind.PRIMARY, connected)
    }
    PhotoAccessCard()
    if (transfers.isNotEmpty()) LaneCard {
        CardTitle("Transfers", LaneIcons.File)
        transfers.forEach { TransferRow(it) }
    }
}

@Composable
private fun TransferRow(transfer: Transfer) {
    val context = LocalContext.current
    val files = context.nearlane.files
    Text(transfer.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    Quiet(TransferNotices.describe(context, transfer))
    if (transfer.isRunning) LinearProgressIndicator({ transfer.fraction }, Modifier.fillMaxWidth())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (transfer.isRunning || transfer.interrupted) Pill("Cancel", { files.cancel(transfer.id) }) else {
            if (transfer.canRetry) Pill("Try Again", { files.retry(transfer.id) })
            if (transfer.state == TransferState.DONE) TransferNotices.openIntent(transfer)?.let { open ->
                Pill("Open", {
                    try { context.startActivity(open) } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "No app can open this file", Toast.LENGTH_LONG).show()
                    }
                })
            }
            Pill("Remove from List", { files.clear(transfer.id) })
        }
    }
}

@Composable
private fun PhotoAccessCard() {
    val context = LocalContext.current
    val photos = context.nearlane.photos
    val access by photos.access.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answer ->
        photos.refreshAccess(always = true)
        // Android stops showing the question after two refusals.
        if (answer.values.none { it }) scope.launch { NotificationAccess.openAppInfo(context) }
    }
    LifecycleResumeEffect(Unit) { photos.refreshAccess(); onPauseOrDispose { } }
    LaneCard {
        CardTitle("Recent photos on your Mac", LaneIcons.Camera)
        Quiet(when (access) {
            PhotoAccess.ALL -> "Your Mac can show this phone's recent photos. They go only to your paired Mac, over your own network."
            PhotoAccess.LIMITED -> "Your Mac can show only the photos you chose."
            PhotoAccess.UNCLEAR -> "You chose some photos, but “All files access” is on for the wallpaper, and then Android doesn't say which ones. " +
                "So your Mac shows none. Allow all photos, or turn off All files access."
            PhotoAccess.NONE -> "Let Nearlane read your photos to see them on your Mac. They go only to your paired Mac, over your own network."
        })
        if (access != PhotoAccess.ALL) Pill(if (access == PhotoAccess.LIMITED) "Choose Photos" else "Allow Photos", { ask.launch(PhonePhotos.permissions) })
    }
}
