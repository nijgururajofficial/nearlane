package app.nearlane.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.nearlane.core.MutedApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What is wrong with notification access and exactly how to fix it. Shows nothing when all is well. */
@Composable
fun AccessRepair(access: Access) {
    if (access == Access.ON || access == Access.STARTING) return
    val context = LocalContext.current
    LaneCard {
        CardTitle(when (access) {
            Access.REVOKED -> "Notification access was turned off"
            Access.STUCK -> "Android isn't sending notifications to Nearlane"
            else -> "Turn on notification access"
        })
        Quiet(if (access == Access.STUCK) "Turning the switch off and on again fixes this." else "Your Mac gets no notifications until it's on.")
        val switch = "Allow notification access"
        val steps = if (access == Access.STUCK) {
            listOf("Tap Open Settings below.", "Turn off “$switch” for Nearlane, and confirm.", "Turn it back on and tap Allow.")
        } else {
            listOf("Tap Open Settings below.", "Turn on “$switch” for Nearlane.", "Tap Allow, then come back here.")
        }
        steps.forEachIndexed { i, step -> Text("${i + 1}. $step") }
        Pill("Open Settings", { NotificationAccess.openSettings(context) }, kind = Kind.WARNING)
        if (access != Access.STUCK) {
            Quiet("If the switch is grey or says “Restricted setting”: tap Open App Info, tap the three dots at the top right, " +
                "tap “Allow restricted settings”, then start again from step 1.")
            Pill("Open App Info", { NotificationAccess.openAppInfo(context) })
        }
    }
}

private class InstalledApp(val packageName: String, val label: String, val icon: ImageBitmap?)

private fun launchableApps(context: Context): List<InstalledApp> {
    val packages = context.packageManager
    return packages.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .map { it.activityInfo.applicationInfo }.distinctBy { it.packageName }.filter { it.packageName != context.packageName }
        .map { InstalledApp(it.packageName, it.loadLabel(packages).toString(), it.loadIcon(packages).toBitmap(96, 96, Bitmap.Config.ARGB_8888).asImageBitmap()) }
}

@Composable
fun NotificationScreen(access: Access, muted: List<MutedApp>, onMute: (String, String, Boolean) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val installed by produceState<List<InstalledApp>?>(null) { value = withContext(Dispatchers.IO) { launchableApps(context) } }
    var search by remember { mutableStateOf("") }
    val mutedPackages = muted.map { it.packageName }.toSet()
    // Muted when the screen opened. Kept fixed so rows don't jump as they are switched.
    val first = remember { mutedPackages }
    val apps = installed?.let { list ->
        val known = list.map { it.packageName }.toSet()
        (list + muted.filter { it.packageName !in known }.map { InstalledApp(it.packageName, it.app, null) })
            .filter { it.label.contains(search.trim(), ignoreCase = true) }
            .sortedWith(compareBy({ it.packageName !in first }, { it.label.lowercase() }))
    }

    Box(Modifier.fillMaxSize().safeDrawingPadding(), Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 560.dp).fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClose) { Icon(LaneIcons.Back, "Back") }
                    Title("Notifications")
                }
            }
            if (access != Access.ON && access != Access.STARTING) item { AccessRepair(access) }
            item { Quiet("Choose which apps show notifications on your Mac. A muted app's notifications never leave this phone.") }
            item { OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("Search apps") }, singleLine = true, shape = RoundedCornerShape(16.dp)) }
            if (apps == null) item { Quiet("Loading apps…") }
            else if (apps.isEmpty()) item { Quiet("No matching apps.") }
            items(apps.orEmpty(), key = { it.packageName }) { app ->
                val allowed = app.packageName !in mutedPackages
                Row(
                    Modifier.fillMaxWidth().clip(CardShape).background(palette.card).border(1.dp, palette.line, CardShape)
                        .toggleable(allowed, role = Role.Switch) { onMute(app.packageName, app.label, !it) }.padding(horizontal = 14.dp, vertical = 10.dp),
                    Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
                ) {
                    app.icon?.let { Image(it, null, Modifier.size(36.dp)) }
                    Column(Modifier.weight(1f)) { Text(app.label, fontWeight = FontWeight.SemiBold); Quiet(if (allowed) "Allowed" else "Muted") }
                    LaneSwitch(allowed)
                }
            }
        }
    }
}
