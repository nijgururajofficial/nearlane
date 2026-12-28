package app.nearlane.android

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearlane.core.Event
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.FileRelay
import app.nearlane.core.Key
import app.nearlane.core.Link
import app.nearlane.core.TransferState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Remembers how far someone got with the getting started list. */
class Setup(context: Context, files: FileRelay, scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("setup", Context.MODE_PRIVATE)
    private val _sent = MutableStateFlow(prefs.getBoolean("sent", false))
    private val _hidden = MutableStateFlow(prefs.getBoolean("hidden", false))
    /** A file has arrived in either direction. */
    val sent: StateFlow<Boolean> = _sent.asStateFlow()
    val hidden: StateFlow<Boolean> = _hidden.asStateFlow()

    init {
        val log = context.nearlane.log
        scope.launch {
            val ended = mutableSetOf<UUID>()
            files.transfers.collect { all ->
                for (file in all) if (file.isRunning) ended -= file.id else if (ended.add(file.id)) {
                    log.add(Event.TRANSFER_ENDED, Key.STATE of file.state, Key.INCOMING of file.incoming, *listOfNotNull(file.problem?.let { Key.WHY of it }).toTypedArray())
                    if (file.state == TransferState.DONE && !_sent.value) { prefs.edit { putBoolean("sent", true) }; _sent.value = true }
                }
            }
        }
    }

    fun hide() { prefs.edit { putBoolean("hidden", true) }; _hidden.value = true }
}

/** The same five steps as on the Mac. Goes away once they are done, or when someone hides it. */
@Composable
fun GetStartedCard(access: Access, connected: Boolean, pick: () -> Unit) {
    val context = LocalContext.current
    val setup = context.nearlane.setup
    val sent by setup.sent.collectAsStateWithLifecycle()
    val hidden by setup.hidden.collectAsStateWithLifecycle()
    val (alerts, askAlerts) = if (Build.VERSION.SDK_INT >= 33) rememberPermission(Manifest.permission.POST_NOTIFICATIONS) else true to {}
    val allowed = access == Access.ON && alerts
    if (hidden || sent && allowed) return
    LaneCard(spacing = 14.dp) {
        CardTitle("Get started")
        Step(1, "Install Nearlane on both", done = true)
        Step(2, "Join the same Wi-Fi", done = true)
        Step(3, "Scan the code on your Mac", done = true)
        Step(4, "Allow notifications", done = allowed, detail = when {
            allowed -> null
            access != Access.ON -> "So your Mac can show them. Tap Set Up and turn on Nearlane."
            else -> "So Nearlane can show links and files from your Mac."
        }) {
            if (access != Access.ON) Pill("Set Up", { NotificationAccess.openSettings(context) }, kind = Kind.PRIMARY)
            else Pill("Allow", askAlerts, kind = Kind.PRIMARY)
        }
        Step(5, "Send your first file", done = sent, detail = if (connected) "It lands in Downloads on your Mac." else "Ready when your Mac is connected.") {
            Pill("Choose a File", pick, kind = if (allowed) Kind.PRIMARY else Kind.PLAIN, enabled = connected)
        }
        Pill("Hide This List", setup::hide)
    }
}

@Composable
fun Step(number: Int, title: String, done: Boolean, detail: String? = null, action: (@Composable () -> Unit)? = null) =
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.size(28.dp).background(if (done) palette.greenTint else palette.raised, CircleShape).border(1.dp, if (done) palette.greenTint else palette.line, CircleShape)
                .semantics { contentDescription = if (done) "Done" else "Step $number" },
            Alignment.Center,
        ) {
            if (done) Icon(LaneIcons.Check, null, Modifier.size(16.dp), palette.green) else Text("$number", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
            Column {
                Text(title, fontWeight = FontWeight.SemiBold, color = if (done) palette.muted else palette.ink)
                if (!done && detail != null) Quiet(detail)
            }
            if (!done) action?.invoke()
        }
    }

/** Privacy and the debug log. */
@Composable
fun HelpCard(onPrivacy: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri: Uri? ->
        if (uri != null) scope.launch {
            result = if (withContext(Dispatchers.IO) { DebugLog.write(context, uri) }) "Log saved." else "The log couldn't be saved there. Try another place."
        }
    }
    LaneCard {
        CardTitle("Privacy and help", LaneIcons.Shield)
        Quiet("If something doesn't work, export the debug log and send it with your report. It lists when the phone connected and what went wrong. " +
            "It never contains notification text, clipboard text, file names, file contents or photos.")
        Pill("Export Debug Log", { save.launch("nearlane-phone-log.txt") })
        result?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.SemiBold) }
        Pill("How Nearlane Handles Your Data", onPrivacy)
    }
}

object DebugLog {
    fun write(context: Context, to: Uri): Boolean = try {
        // "wt" also empties a file that was picked to be replaced.
        context.contentResolver.openOutputStream(to, "wt")?.use { it.write(text(context).toByteArray()) } != null
    } catch (_: IOException) { false } catch (_: SecurityException) { false }

    fun text(context: Context): String {
        val app = context.nearlane
        val state = app.link.state.value
        return app.log.export(listOf(
            "App" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            "Phone" to "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})",
            "Paired" to "${state.trust.mac != null}",
            "Connection" to when (val link = state.link) {
                is Link.Waiting -> "waiting, ${link.why.name.lowercase()}"
                is Link.Connected -> "connected"
                Link.Connecting -> "connecting"
                Link.Idle -> "idle"
            },
            "Network" to app.network.kind,
            "Notification access" to app.access.state.value.name.lowercase(),
            "Battery limits" to app.background.risk.name.lowercase(),
            "Stopped by Android this week" to "${app.background.stops}",
        ))
    }
}
