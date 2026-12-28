package app.nearlane.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.nearlane.core.Pairing
import app.nearlane.core.PairingPayload
import kotlinx.coroutines.delay

private fun Context.has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Permission state that also notices changes made in system settings. */
@Composable
fun rememberPermission(permission: String): Pair<Boolean, () -> Unit> {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(context.has(permission)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LifecycleResumeEffect(permission) { granted = context.has(permission); onPauseOrDispose { } }
    return granted to { launcher.launch(permission) }
}

/** Whether the phone is on Wi-Fi or a wired network, checked again every second while it is showing. */
@Composable
private fun rememberOnline(): Boolean {
    val network = LocalContext.current.nearlane.network
    val online by produceState(network.online) { while (true) { value = network.online; delay(1_000) } }
    return online
}

/** One message in the middle of the screen, with its buttons. Scrolls when large text needs the room. */
@Composable
fun Centered(content: @Composable ColumnScope.() -> Unit) = Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), Alignment.Center) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).widthIn(max = 420.dp).fillMaxWidth().padding(24.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally, content,
    )
}

@Composable
private fun BigBadge(icon: ImageVector, tone: Tone = Tone.BLUE) = IconBadge(icon, tone, 60.dp, CircleShape)

@Composable
fun OnboardingScreen(access: Access, onPrivacy: () -> Unit, onDone: () -> Unit) = Centered {
    LaneLine(live = true)
    Title("Connect this phone to your Mac", align = TextAlign.Center)
    Quiet("Nearlane links the two directly over your Wi-Fi. There is no account, and nothing goes through the internet.", align = TextAlign.Center)
    LaneCard(spacing = 14.dp) {
        PermissionRow(LaneIcons.Camera, "Camera", "Scans the pairing code on your Mac. You can paste a link instead.", Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) {
            HorizontalDivider(color = palette.line)
            PermissionRow(LaneIcons.Phone, "Nearlane's own notifications", "Shows the connection, links from your Mac, and a Stop button when your Mac rings this phone.", Manifest.permission.POST_NOTIFICATIONS)
        }
        HorizontalDivider(color = palette.line)
        val context = LocalContext.current
        SetupRow(
            LaneIcons.Bell, "Notification access", "Lets Nearlane read other apps' notifications, show them on your Mac, and dismiss or reply when you do so there. " +
                "They go only to your paired Mac, over your own network. You can mute any app.",
            done = access == Access.ON, button = "Set Up", buttonLabel = "Set up notification access",
        ) { NotificationAccess.openSettings(context) }
        if (access != Access.ON) Quiet("On the next screen, turn on “Allow notification access” and tap Allow. Android warns that Nearlane can read every notification, " +
            "because it has no smaller permission for this. You can skip it and turn it on later.")
    }
    Pill("Continue", onDone, Modifier.fillMaxWidth(), Kind.PRIMARY)
    Pill("How Nearlane Handles Your Data", onPrivacy, Modifier.fillMaxWidth())
}

@Composable
private fun PermissionRow(icon: ImageVector, title: String, why: String, permission: String) {
    val (granted, request) = rememberPermission(permission)
    SetupRow(icon, title, why, granted, "Allow", "Allow $title", request)
}

@Composable
private fun SetupRow(icon: ImageVector, title: String, why: String, done: Boolean, button: String, buttonLabel: String, onClick: () -> Unit) =
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        IconBadge(icon, if (done) Tone.GREEN else Tone.BLUE)
        Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
            Column { Text(title, fontWeight = FontWeight.SemiBold); Quiet(why) }
            if (done) Chip("On", Tone.GREEN) else Pill(button, onClick, Modifier.semantics { contentDescription = buttonLabel })
        }
    }

@Composable
fun UnpairedScreen(owed: List<String>, onPair: () -> Unit) = Centered {
    BigBadge(LaneIcons.Mac)
    Title("Pair with your Mac", align = TextAlign.Center)
    val network = rememberOnline()
    LaneCard(spacing = 14.dp) {
        Step(1, "Install Nearlane on your Mac", done = false, detail = "Open it there. It shows the same steps.")
        Step(2, "Join the same Wi-Fi", done = false, detail = if (network) "This phone is on a network. Check that your Mac is on the same one."
            else "This phone isn't on Wi-Fi. Turn it on and join the network your Mac uses.") {
            if (!network) { val context = LocalContext.current; Pill("Wi-Fi Settings", { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }) }
        }
        Step(3, "Scan the code on your Mac", done = false, detail = "On the Mac, click Pair a Phone. Then tap the button below.")
    }
    Pill("Scan Pairing Code", onPair, Modifier.fillMaxWidth(), Kind.PRIMARY)
    owed.forEach { Quiet("$it hasn't heard that you unpaired it. It will be told the next time it's reachable.", align = TextAlign.Center) }
}

@Composable
fun ScannerScreen(onPayload: (PairingPayload) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val (cameraAllowed, requestCamera) = rememberPermission(Manifest.permission.CAMERA)
    var cameraBroken by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var link by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }

    fun accept(text: String) {
        if (done) return
        when (val result = PairingPayload.parse(text)) {
            is PairingPayload.Result.Ok -> { done = true; onPayload(result.payload) }
            PairingPayload.Result.NewerVersion -> problem = "This code is from a newer Nearlane. Update the app on this phone."
            PairingPayload.Result.NotLocal -> problem = "This code points to an internet address. For safety, Nearlane pairs only on a private network, such as home Wi-Fi."
            PairingPayload.Result.NotNearlane -> problem = "That isn't a Nearlane pairing code."
        }
    }

    Centered {
        val shape = RoundedCornerShape(28.dp)
        Title("Point at the code on your Mac", align = TextAlign.Center)
        when {
            cameraBroken -> LaneCard { Quiet("No camera is available. Paste the link from your Mac instead.") }
            cameraAllowed -> Box(Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(1f).clip(shape).background(Color(0xFF1C1C1C)).border(3.dp, palette.blue, shape)) {
                QrScanner(::accept, { cameraBroken = true }, Modifier.fillMaxSize())
                ScanLine()
            }
            else -> LaneCard {
                CardTitle("Nearlane needs the camera to scan the code", LaneIcons.Camera)
                Quiet("If Allow Camera does nothing, tap Open Settings, then Permissions, and allow Camera.")
                Pill("Allow Camera", requestCamera, Modifier.fillMaxWidth(), Kind.PRIMARY)
                Pill("Open Settings", {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }, Modifier.fillMaxWidth())
            }
        }
        problem?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = palette.orange, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center) }
        OutlinedTextField(link, { link = it; problem = null }, Modifier.fillMaxWidth(), label = { Text("Or paste the pairing link") }, singleLine = true, shape = RoundedCornerShape(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Pill("Cancel", onClose, Modifier.weight(1f))
            Pill("Pair", { accept(link) }, Modifier.weight(1f), Kind.PRIMARY, enabled = link.isNotBlank())
        }
    }
}

@Composable
private fun ScanLine() {
    val y by rememberInfiniteTransition(label = "scan").animateFloat(0.1f, 0.9f, infiniteRepeatable(tween(1600), RepeatMode.Reverse), label = "line")
    Canvas(Modifier.fillMaxSize()) {
        drawLine(Color(0xFF8AB0FF), Offset(20.dp.toPx(), size.height * y), Offset(size.width - 20.dp.toPx(), size.height * y), 3.dp.toPx(), StrokeCap.Round)
    }
}

@Composable
fun PairingScreen(pairing: Pairing, onConfirm: () -> Unit, onCancel: () -> Unit, onRetry: () -> Unit) = Centered {
    val wide = Modifier.fillMaxWidth()
    when (pairing) {
        Pairing.None -> Unit
        is Pairing.Connecting -> {
            CircularProgressIndicator(Modifier.size(48.dp), palette.blue, trackColor = palette.blueTint)
            Title("Connecting to ${pairing.macName}", align = TextAlign.Center)
            Pill("Cancel", onCancel, wide)
        }
        is Pairing.Verifying -> {
            Title("Does ${pairing.macName} show this code?", align = TextAlign.Center)
            Text(
                "${pairing.code.take(3)} ${pairing.code.drop(3)}",
                Modifier.clip(CardShape).background(palette.card).border(1.dp, palette.line, CardShape).padding(horizontal = 24.dp, vertical = 14.dp)
                    .semantics { contentDescription = pairing.code.toList().joinToString(" ") },
                fontSize = 42.sp, lineHeight = 50.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            )
            if (pairing.confirmedHere) Text("Now confirm on the Mac.", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.SemiBold)
            Quiet("If the codes differ, cancel. Someone else may be trying to connect.", align = TextAlign.Center)
            if (!pairing.confirmedHere) Pill("Codes Match", onConfirm, wide, Kind.PRIMARY)
            Pill("Cancel", onCancel, wide)
        }
        is Pairing.Failed -> {
            BigBadge(LaneIcons.Mac, Tone.ORANGE)
            Title("Not paired", align = TextAlign.Center)
            Quiet(pairing.reason, align = TextAlign.Center)
            Pill("Scan Again", onRetry, wide, Kind.PRIMARY)
            Pill("Close", onCancel, wide)
        }
    }
}

@Composable
fun PairedScreen(macName: String, onDone: () -> Unit) = Centered {
    BigBadge(LaneIcons.Check, Tone.GREEN)
    Title("Paired with $macName", align = TextAlign.Center)
    Quiet("The two reconnect on their own whenever they share your Wi-Fi. Next, send your first file.", align = TextAlign.Center)
    Pill("Continue", onDone, Modifier.fillMaxWidth(), Kind.PRIMARY)
}

/** Covers everything, because someone holding a loud phone wants one big button. */
@Composable
fun RingingScreen(onStop: () -> Unit) = Centered {
    BigBadge(LaneIcons.Bell, Tone.ORANGE)
    Title("Ringing", align = TextAlign.Center)
    Quiet("Your Mac is looking for this phone.", align = TextAlign.Center)
    Pill("Stop Ringing", onStop, Modifier.fillMaxWidth().heightIn(min = 64.dp), Kind.WARNING)
}
