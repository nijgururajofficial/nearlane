package app.nearlane.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearlane.core.Link
import app.nearlane.core.LinkState
import app.nearlane.core.PhoneFeature
import app.nearlane.core.TrustedMac
import app.nearlane.core.VideoStart
import app.nearlane.core.VideoState
import app.nearlane.core.Why
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HomeTab(val label: String, val icon: ImageVector) {
    HOME("Home", LaneIcons.Home), FILES("Files", LaneIcons.Folder), CLIPBOARD("Clipboard", LaneIcons.Clipboard), SETTINGS("Settings", LaneIcons.Settings)
}

private sealed interface Echo { data object Running : Echo; data object NoAnswer : Echo; data class Ok(val ms: Long) : Echo }

@Composable
fun HomeScreen(
    state: LinkState, mac: TrustedMac, access: Access, tab: HomeTab, onTab: (HomeTab) -> Unit, onApps: () -> Unit, onPrivacy: () -> Unit,
    appearance: Appearance, onAppearance: (Appearance) -> Unit,
) {
    val app = LocalContext.current.nearlane
    val scope = rememberCoroutineScope()
    val connected = state.link is Link.Connected
    var echo by remember(connected) { mutableStateOf<Echo?>(null) }
    suspend fun measure() { echo = Echo.Running; echo = app.link.echo()?.let { Echo.Ok(it.coerceAtLeast(1)) } ?: Echo.NoAnswer }
    LaunchedEffect(connected) { if (connected) measure() }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)), Alignment.TopCenter) {
            // Each tab starts at its own top.
            key(tab) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).widthIn(max = 560.dp).fillMaxWidth().padding(16.dp),
                    Arrangement.spacedBy(12.dp),
                ) {
                    when (tab) {
                        HomeTab.HOME -> Home(mac, state, echo, access, onTab, onApps)
                        HomeTab.FILES -> FilesTab(connected)
                        HomeTab.CLIPBOARD -> ClipboardTab(connected)
                        HomeTab.SETTINGS -> SettingsTab(mac, connected, echo, access, { scope.launch { measure() } }, onApps, onPrivacy, appearance, onAppearance)
                    }
                }
            }
        }
        TabBar(tab, onTab)
    }
}

@Composable
private fun TabBar(selected: HomeTab, onTab: (HomeTab) -> Unit) = Column(Modifier.background(palette.bar)) {
    HorizontalDivider(color = palette.line)
    Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp).selectableGroup()) {
        HomeTab.entries.forEach { tab ->
            val on = tab == selected
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).selectable(on, role = Role.Tab) { onTab(tab) }.padding(vertical = 3.dp),
                Arrangement.spacedBy(3.dp), Alignment.CenterHorizontally,
            ) {
                Box(Modifier.background(if (on) palette.blueTint else Color.Transparent, CircleShape).padding(horizontal = 18.dp, vertical = 5.dp)) {
                    Icon(tab.icon, null, Modifier.size(22.dp), if (on) palette.blue else palette.muted)
                }
                Text(tab.label, color = if (on) palette.ink else palette.muted, maxLines = 1,
                    // Shrinks to fit when the phone's text is set very large, like Android's own tab bars.
                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 13.sp, stepSize = 0.5.sp),
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium)
            }
        }
    }
}

// Home

@Composable
private fun ColumnScope.Home(mac: TrustedMac, state: LinkState, echo: Echo?, access: Access, onTab: (HomeTab) -> Unit, onApps: () -> Unit) {
    val app = LocalContext.current.nearlane
    val link = state.link
    val connected = link is Link.Connected
    val muted by app.notifications.muted.collectAsStateWithLifecycle()
    val paused by app.tools.clipboardPaused.collectAsStateWithLifecycle()
    val pick = rememberFilePicker()

    LaneCard(padding = 18.dp) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Laptop(connected)
            Title(mac.name, Modifier.padding(top = 12.dp), TextAlign.Center)
            Row(Modifier.padding(top = 4.dp, bottom = 14.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (connected) Box(Modifier.size(9.dp).background(palette.green, CircleShape))
                Quiet(presence(link), align = TextAlign.Center)
            }
            Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) {
                Stat(when (echo) { is Echo.Ok -> "${echo.ms} ms"; Echo.NoAnswer -> "No answer"; Echo.Running -> "…"; null -> "Away" }, "Lane")
                Stat(if (connected) signal(app.network) else "Away", "Signal")
                Stat(when (access) { Access.ON -> "On"; Access.STARTING -> "Starting"; else -> "Off" }, "Alerts")
            }
        }
    }
    ConnectionCard(state)
    ReceivedCards()
    GetStartedCard(access, connected, pick)
    Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(10.dp)) {
        Action(LaneIcons.Clipboard, "Clipboard", if (paused) "Paused" else "Send or sync", Tone.GREEN) { onTab(HomeTab.CLIPBOARD) }
        Action(LaneIcons.Bell, "Alerts", if (muted.isEmpty()) "Choose apps" else "${muted.size} muted", Tone.ORANGE, onApps)
        Action(LaneIcons.Send, "Send file", if (connected) "Choose files" else "When connected", Tone.BLUE, if (connected) pick else null)
    }
    VideoCard(connected)
    HealthCard(access)
}

private fun presence(link: Link) = when (link) {
    is Link.Connected -> "Connected"
    is Link.Waiting -> "Not connected"
    else -> "Connecting…"
}

private fun signal(network: LocalNetwork): String {
    if (network.kind == "ethernet") return "Wired"
    val dbm = network.signalDbm ?: return "Wi-Fi"
    return if (dbm >= -60) "Strong" else if (dbm >= -72) "Fair" else "Weak"
}

/** The Mac, showing its own wallpaper once that has arrived. */
@Composable
private fun Laptop(on: Boolean) {
    val jpeg by LocalContext.current.nearlane.wallpapers.mac.collectAsStateWithLifecycle()
    val wallpaper by produceState<ImageBitmap?>(null, jpeg) {
        value = jpeg?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    }
    val frame = Color(0xFF1F1F1F)
    val top = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
    val blue = if (on) listOf(Color(0xFF3F74E8), Color(0xFF9CC0FF)) else listOf(palette.raised, palette.raised)
    Column(Modifier.widthIn(max = 280.dp).fillMaxWidth(0.78f).alpha(if (on || wallpaper == null) 1f else 0.5f), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth(0.86f).aspectRatio(1.55f).clip(top).background(Brush.linearGradient(blue))) {
            wallpaper?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            Box(Modifier.fillMaxSize().border(5.dp, frame, top))
        }
        Box(
            Modifier.fillMaxWidth().height(10.dp).background(Color(0xFFA6A6A6), RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp)),
            Alignment.TopCenter,
        ) { Box(Modifier.size(44.dp, 4.dp).background(Color(0xFF7C7C7C), RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp))) }
    }
}

private val TileShape = RoundedCornerShape(16.dp)

@Composable
private fun RowScope.Stat(value: String, label: String) = Column(
    Modifier.weight(1f).fillMaxHeight().background(palette.raised, TileShape).border(1.dp, palette.line, TileShape)
        .semantics(mergeDescendants = true) { }.padding(horizontal = 4.dp, vertical = 10.dp),
    Arrangement.Center, Alignment.CenterHorizontally,
) { LargeText(value); Quiet(label) }

@Composable
private fun RowScope.Action(icon: ImageVector, title: String, detail: String, tone: Tone, onClick: (() -> Unit)?) = Column(
    Modifier.weight(1f).fillMaxHeight().alpha(if (onClick == null) 0.55f else 1f).clip(CardShape).background(palette.card).border(1.dp, palette.line, CardShape)
        .clickable(onClick != null, role = Role.Button) { onClick?.invoke() }.padding(horizontal = 6.dp, vertical = 14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    IconBadge(icon, tone, shape = CircleShape)
    Text(title, Modifier.padding(top = 8.dp), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    Text(detail, color = palette.muted, fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.Center)
}

/** This phone's camera or screen on the Mac. */
@Composable
private fun VideoCard(connected: Boolean) {
    val video = LocalContext.current.nearlane.video
    val state by video.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var asking by remember(connected) { mutableStateOf(false) }
    var unanswered by remember(connected) { mutableStateOf(false) }
    fun offer(source: String) { scope.launch { asking = true; unanswered = false; unanswered = !video.offer(source); asking = false } }
    val live = state as? PhoneVideo.State.Live
    LaneCard {
        CardTitle("Show on your Mac", LaneIcons.Mirror)
        if (live != null) {
            Quiet(if (live.source == VideoStart.CAMERA) "Your Mac is using this phone's camera." else "Your Mac is showing this screen, including notifications and anything you type.")
            Pill("Stop", { video.ended(VideoState.STOPPED) }, Modifier.fillMaxWidth(), Kind.WARNING)
        } else {
            Quiet("Use this phone as a camera, or show its screen in a window on your Mac. Only your paired Mac sees it, and there is no sound.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Use Camera", { offer(VideoStart.CAMERA) }, Modifier.weight(1f), enabled = connected && !asking)
                Pill("Mirror Screen", { offer(VideoStart.SCREEN) }, Modifier.weight(1f), enabled = connected && !asking)
            }
            if (unanswered) Quiet("Your Mac didn't answer. It may need the latest Nearlane.")
        }
        if (live?.source != VideoStart.CAMERA) ControlRow()
    }
}

/** Whether the Mac may also tap and type while it shows the screen. */
@Composable
private fun ControlRow() {
    val context = LocalContext.current
    val control by PhoneControl.running.collectAsStateWithLifecycle()
    var explaining by rememberSaveable { mutableStateOf(false) }
    HorizontalDivider()
    Quiet(if (control != null) "Your Mac can tap, swipe and type here while it shows this screen." else "Your Mac can only look. You can let it tap, swipe and type here too, while it shows this screen.")
    if (control != null) Pill("Turn Off Control", { control?.disableSelf() }) else Pill("Allow Control", { explaining = true })
    if (explaining && control == null) {
        AlertDialog(
            onDismissRequest = { explaining = false },
            title = { Title("Let your Mac control this phone?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Android lets apps do this only through accessibility, so you turn it on in its settings:")
                    listOf("Tap Open Settings below.", "Tap “Nearlane control”. It may be under “Downloaded apps” or “Installed apps”.", "Turn it on, tap Allow, then come back here.")
                        .forEachIndexed { i, step -> Text("${i + 1}. $step") }
                    Quiet("It works only for your paired Mac, and only while the Mac shows this screen.")
                    if (Build.VERSION.SDK_INT >= 33) Quiet("Android warns that such apps can read the whole screen. This one asks only to tap, swipe and type.")
                    if (Build.VERSION.SDK_INT >= 33) {
                        Quiet("If it's grey or says “Restricted setting”: tap Open App Info, tap the three dots at the top right, tap “Allow restricted settings”, then start again.")
                        Pill("Open App Info", { NotificationAccess.openAppInfo(context) })
                    }
                }
            },
            confirmButton = { Pill("Open Settings", { explaining = false; PhoneControl.openSettings(context) }, kind = Kind.PRIMARY) },
            dismissButton = { Pill("Not Now", { explaining = false }) },
        )
    }
}

/** Says why there is no connection, and offers whatever can be done about it here. */
@Composable
private fun ConnectionCard(state: LinkState) {
    val why = (state.link as? Link.Waiting)?.why ?: return
    val context = LocalContext.current
    val text = LinkText.of(state)
    LaneCard {
        CardTitle(text.title, LaneIcons.Mac)
        text.detail?.let { Quiet(it) }
        if (why == Why.NO_ANSWER) Quiet("If the Mac is awake with Nearlane open, check that neither device uses a guest network or a VPN that blocks local connections.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (why) {
                Why.NO_NETWORK, Why.OTHER_NETWORK -> Pill("Wi-Fi Settings", { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }, kind = Kind.PRIMARY)
                else -> Unit
            }
            if (why != Why.NO_NETWORK) Pill("Try Again", { context.nearlane.link.retryNow() })
        }
    }
}

/** What Android can quietly turn off, and how to put it back. */
@Composable
private fun HealthCard(access: Access) {
    val context = LocalContext.current
    val alerts = Build.VERSION.SDK_INT < 33 || rememberPermission(Manifest.permission.POST_NOTIFICATIONS).first

    LaneCard {
        CardTitle("Permission health", LaneIcons.Shield)
        HealthRow(LaneIcons.Bell, "Notification access", access == Access.ON, if (access == Access.STARTING) "Starting" else "Off")
        HealthRow(LaneIcons.Phone, "Nearlane's own notifications", alerts, "Off")
        if (!alerts) {
            Quiet("Links from your Mac appear only on this screen, and unlocking the phone is the way to stop it ringing. " +
                "To fix this, tap Open Settings and turn on “All Nearlane notifications”.")
            Pill("Open Settings", {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            })
        }
        BatteryHealth()
    }
    AccessRepair(access)
}

/** Whether the phone lets Nearlane keep running, with the steps for this phone's maker. */
@Composable
private fun BatteryHealth() {
    val context = LocalContext.current
    val health = context.nearlane.background
    val guide = remember { BatteryGuide.forPhone() }
    var risk by remember { mutableStateOf(health.risk) }
    var stops by remember { mutableIntStateOf(health.stops) }
    var checked by remember { mutableStateOf(health.checked) }
    var showing by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        risk = health.risk; stops = health.stops
        onPauseOrDispose { }
    }
    // Some makers stop apps whatever Android's own setting says, so being stopped counts more than the setting.
    val fine = stops == 0 && risk == BackgroundHealth.Risk.NONE
    val limited = stops == 0 && risk == BackgroundHealth.Risk.LIMITED
    HealthRow(LaneIcons.Battery, "Runs in the background", fine, when {
        stops > 0 -> "Interrupted"
        risk == BackgroundHealth.Risk.FORBIDDEN -> "Blocked"
        else -> "Limited"
    })
    if (limited && checked && !showing) {
        // Done was tapped, but Android still says otherwise. Stay brief, and don't call it fine.
        Quiet("Android may still pause Nearlane while the phone sleeps. Set its battery use to Unrestricted to prevent that.")
        Pill("Show Steps", { showing = true })
        return
    }
    if (fine && !showing) {
        if (guide.maker != null && !checked) Pill("${guide.maker} Battery Tips", { showing = true })
        return
    }
    Quiet(when {
        stops > 0 -> "Your phone stopped Nearlane ${if (stops == 1) "once" else "$stops times"} this week, so your Mac lost the connection. These settings prevent it."
        risk == BackgroundHealth.Risk.FORBIDDEN -> "Background use is turned off for Nearlane, so it can't stay connected while you use other apps."
        fine -> "${guide.maker} phones have extra battery settings that can stop apps. Check these if the connection drops while the phone isn't being used."
        else -> "Your phone may stop the connection to save battery while you're not using it."
    })
    guide.steps.forEachIndexed { i, step -> Text("${i + 1}. $step") }
    Quiet("Names differ a little between Android versions.")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill("Open App Info", { NotificationAccess.openAppInfo(context) }, kind = Kind.PRIMARY)
        Pill("Done", { health.markChecked(); checked = true; stops = 0; showing = false; risk = health.risk })
    }
}

@Composable
private fun HealthRow(icon: ImageVector, title: String, ok: Boolean, problem: String) = Row(
    Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }.padding(vertical = 3.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
) {
    Icon(icon, null, Modifier.size(20.dp), palette.muted)
    Text(title, Modifier.weight(1f))
    Chip(if (ok) "On" else problem, if (ok) Tone.GREEN else Tone.ORANGE)
}

/** Links and text the Mac sent, waiting for a decision. */
@Composable
private fun ReceivedCards() {
    val context = LocalContext.current
    val received = context.nearlane.received
    val items by received.items.collectAsStateWithLifecycle()
    items.forEach { item ->
        LaneCard {
            CardTitle(if (item.link != null) "Link from your Mac" else "Text from your Mac", if (item.link != null) LaneIcons.Link else LaneIcons.Text)
            Text(item.text, maxLines = 6, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.link != null) Pill("Open", { (context as? Activity)?.let { received.open(it, item.id) } }, kind = Kind.PRIMARY)
                Pill("Copy", { received.copy(item.id) })
                Pill("Dismiss", { received.dismiss(item.id) })
            }
        }
    }
}

// Clipboard

@Composable
private fun ColumnScope.ClipboardTab(connected: Boolean) {
    val app = LocalContext.current.nearlane
    val paused by app.tools.clipboardPaused.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var result by remember(connected) { mutableStateOf<String?>(null) }
    LaneCard(spacing = 14.dp) {
        CardTitle("Clipboard lane")
        LaneLine(live = connected && !paused)
        SwitchRow("Sync clipboard", if (paused) "Paused. Nothing you copy is sent." else "Text you copy on your Mac is ready to paste here.", !paused) {
            app.tools.setClipboardPaused(!it)
        }
        HorizontalDivider(color = palette.line)
        Text("From this phone to your Mac", fontWeight = FontWeight.SemiBold)
        Quiet("After you copy something, open Nearlane within 2 minutes and it's sent. Later than that, tap Send Clipboard here or in Nearlane's notification. " +
            "Android doesn't let apps read the clipboard in the background.")
        Pill("Send Clipboard", { scope.launch { result = app.clipboard.sendNow() } }, Modifier.fillMaxWidth(), Kind.PRIMARY, connected)
        if (!connected) Quiet("Your Mac isn't connected.")
        result?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fontWeight = FontWeight.SemiBold) }
    }
    ReceivedCards()
    LaneCard {
        CardTitle("From any app", LaneIcons.Link)
        Quiet("To send a link or text, tap Share, then Send to Mac.")
    }
}

// Settings

/** Each is enforced on this phone, whatever the Mac asks for. */
@Composable
private fun PermitsCard() {
    val permits = LocalContext.current.nearlane.permits
    val blocked by permits.blocked.collectAsStateWithLifecycle()
    @Composable fun row(feature: PhoneFeature, title: String, detail: String) =
        SwitchRow(title, detail, feature !in blocked) { permits.set(feature, it) }
    LaneCard {
        CardTitle("What your Mac may do", LaneIcons.Shield)
        row(PhoneFeature.NOTIFICATION_ACTIONS, "Use notification buttons", "Reply, and press buttons such as Mark as Read, as if you did it here.")
        row(PhoneFeature.FILES, "Save files here", "They land in Downloads/Nearlane.")
        row(PhoneFeature.PHOTOS, "See recent photos", "Small copies, to look through.")
        if (PhoneFeature.PHOTOS !in blocked) row(PhoneFeature.PHOTO_ORIGINALS, "Copy original photos", "Full size, as they are on this phone.")
        row(PhoneFeature.TEXT, "Send links and text", "They wait on this phone until you open or copy them.")
        row(PhoneFeature.RING, "Ring this phone", "A loud sound for up to a minute, even on silent.")
        row(PhoneFeature.SOUND, "Change the sound mode", "Sound, vibrate, silent and Do Not Disturb.")
        Quiet("The clipboard has its own switch. The camera and screen always ask first.")
    }
}

@Composable
private fun WallpaperCard() {
    val context = LocalContext.current
    val wallpaper = context.nearlane.wallpaper
    val shared by wallpaper.shared.collectAsStateWithLifecycle()
    val chosen by wallpaper.chosen.collectAsStateWithLifecycle()
    var allowed by remember { mutableStateOf(PhoneWallpaper.canReadPicture()) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { failed = !wallpaper.choose(uri) }
    }
    LifecycleResumeEffect(Unit) {
        allowed = PhoneWallpaper.canReadPicture()
        onPauseOrDispose { }
    }
    LaneCard {
        CardTitle("Wallpaper")
        SwitchRow(
            "Show my wallpaper on the Mac",
            when {
                !shared -> "Off. Your Mac shows a plain phone."
                chosen -> "Showing the picture you chose."
                allowed -> "A small copy goes only to your Mac."
                else -> "Showing its colors only."
            },
            shared, wallpaper::setShared,
        )
        if (shared) {
            if (!chosen && !allowed) Quiet("Android doesn't let apps see the wallpaper picture. Choose the same picture here and your Mac will show it.")
            if (failed) Quiet("That picture couldn't be opened. Try another one.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill("Choose Picture", { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                if (chosen) Pill("Stop Using It", { wallpaper.useRealWallpaper() })
            }
            if (!chosen && !allowed && PhoneWallpaper.pictureSupported) {
                HorizontalDivider(color = palette.line)
                Quiet("To follow your wallpaper automatically, Android needs “All files access” turned on for Nearlane. That is a broad " +
                    "permission. Nearlane uses it only to read the wallpaper, and you can turn it off again at any time.")
                Pill("Open Settings", { PhoneWallpaper.openAccess(context) })
            }
        }
    }
}

@Composable
private fun ColumnScope.SettingsTab(
    mac: TrustedMac, connected: Boolean, echo: Echo?, access: Access, onTest: () -> Unit, onApps: () -> Unit, onPrivacy: () -> Unit,
    appearance: Appearance, onAppearance: (Appearance) -> Unit,
) {
    val app = LocalContext.current.nearlane
    val muted by app.notifications.muted.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }

    LaneCard {
        CardTitle("Appearance")
        Row(Modifier.fillMaxWidth().background(palette.raised, CircleShape).border(1.dp, palette.line, CircleShape).padding(4.dp).selectableGroup()) {
            Appearance.entries.forEach { choice ->
                val on = choice == appearance
                Box(
                    Modifier.weight(1f).clip(CircleShape).background(if (on) palette.blue else Color.Transparent)
                        .selectable(on, role = Role.RadioButton) { onAppearance(choice) }.padding(vertical = 12.dp),
                    Alignment.Center,
                ) { Text(choice.label, color = if (on) palette.onBlue else palette.muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
    LaneCard {
        CardTitle("Notifications", LaneIcons.Bell)
        Quiet(when {
            access == Access.STARTING -> "Starting…"
            access != Access.ON -> "Off. Your Mac gets no notifications until access is on."
            muted.isEmpty() -> "Shown on your Mac while connected."
            else -> "Shown on your Mac while connected. Muted apps: ${muted.size}."
        })
        Pill("Choose Apps", onApps)
    }
    PermitsCard()
    WallpaperCard()
    LaneCard {
        CardTitle("Paired Mac")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            IconBadge(LaneIcons.Mac, if (connected) Tone.GREEN else Tone.NEUTRAL)
            Column { Text(mac.name, fontWeight = FontWeight.SemiBold); Quiet(if (connected) "Connected" else "Not connected") }
        }
        HorizontalDivider(color = palette.line)
        Text("Mac's key", fontWeight = FontWeight.SemiBold)
        Text(mac.pin.display, color = palette.muted, fontFamily = FontFamily.Monospace, fontSize = 14.sp)
        HorizontalDivider(color = palette.line)
        when (echo) {
            is Echo.Ok -> Quiet("Answered in ${echo.ms} ms.")
            Echo.NoAnswer -> Quiet("No answer. Check that both are on the same Wi-Fi, then test again.")
            else -> Unit
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("Test Connection", onTest, enabled = connected && echo != Echo.Running)
            Pill("Unpair…", { confirming = true }, kind = Kind.WARNING)
        }
    }
    HelpCard(onPrivacy)
    Quiet("Nearlane ${BuildConfig.VERSION_NAME}", Modifier.fillMaxWidth(), TextAlign.Center)

    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Title("Unpair ${mac.name}?") },
        text = {
            Text(if (connected) "Both devices forget each other. You'll need to scan a new code to connect again."
                else "This phone forgets the Mac now. The Mac forgets this phone the next time they can reach each other.")
        },
        confirmButton = { Pill("Unpair", { confirming = false; app.link.unpair() }, kind = Kind.WARNING) },
        dismissButton = { Pill("Cancel", { confirming = false }) },
    )
}
