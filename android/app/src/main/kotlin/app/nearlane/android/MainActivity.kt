package app.nearlane.android

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.nearlane.core.Link
import app.nearlane.core.Pairing
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ui", Context.MODE_PRIVATE)
        val link = nearlane.link
        // While the app is open it asks by itself. Otherwise a notification does.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                nearlane.video.state.collect { if (it is PhoneVideo.State.Asking) startActivity(VideoActivity.intent(this@MainActivity)) }
            }
        }
        setContent {
            var appearance by remember { mutableStateOf(Appearance.saved(this@MainActivity)) }
            NearlaneTheme(appearance) {
                val state by link.state.collectAsStateWithLifecycle()
                val access by nearlane.access.state.collectAsStateWithLifecycle()
                val muted by nearlane.notifications.muted.collectAsStateWithLifecycle()
                val ringing by nearlane.ringer.ringing.collectAsStateWithLifecycle()
                var onboarded by remember { mutableStateOf(prefs.getBoolean("onboarded", false)) }
                var tab by rememberSaveable { mutableStateOf(HomeTab.HOME) }
                var readingPrivacy by rememberSaveable { mutableStateOf(false) }
                var choosingApps by rememberSaveable { mutableStateOf(false) }
                var scanning by rememberSaveable { mutableStateOf(false) }
                // Set while codes are compared, so success can be shown once.
                var justPaired by rememberSaveable { mutableStateOf(false) }
                val pairing = state.pairing
                val mac = state.trust.mac
                LaunchedEffect(pairing, mac == null) {
                    if (pairing is Pairing.Verifying) justPaired = true
                    else if (pairing !is Pairing.None || mac == null) justPaired = false
                    if (mac == null) { tab = HomeTab.HOME; choosingApps = false }
                }
                Surface(Modifier.fillMaxSize(), color = palette.window, contentColor = palette.ink) {
                    when {
                        ringing -> RingingScreen(nearlane.ringer::stop)
                        readingPrivacy -> {
                            BackHandler { readingPrivacy = false }
                            PrivacyScreen { readingPrivacy = false }
                        }
                        !onboarded -> OnboardingScreen(access, onPrivacy = { readingPrivacy = true }) { prefs.edit { putBoolean("onboarded", true) }; onboarded = true }
                        pairing !is Pairing.None -> {
                            BackHandler { link.cancelPairing() }
                            PairingScreen(pairing, onConfirm = link::confirmPairing, onCancel = link::cancelPairing) {
                                link.dismissPairingError(); scanning = true
                            }
                        }
                        mac == null && scanning -> {
                            BackHandler { scanning = false }
                            ScannerScreen(onPayload = { scanning = false; link.pair(it) }, onClose = { scanning = false })
                        }
                        mac == null -> UnpairedScreen(state.trust.owedUnpair.map { it.name }) { scanning = true }
                        justPaired -> {
                            BackHandler { justPaired = false }
                            PairedScreen(mac.name) { justPaired = false }
                        }
                        choosingApps -> {
                            BackHandler { choosingApps = false }
                            NotificationScreen(access, muted, onMute = { pkg, app, mute -> nearlane.notifications.setMuted(pkg, app, mute) }, onClose = { choosingApps = false })
                        }
                        else -> {
                            BackHandler(tab != HomeTab.HOME) { tab = HomeTab.HOME }
                            HomeScreen(state, mac, access, tab, { tab = it }, { choosingApps = true }, { readingPrivacy = true }, appearance) { it.save(this@MainActivity); appearance = it }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() { super.onResume(); nearlane.video.onScreen = true }
    override fun onPause() { nearlane.video.onScreen = false; super.onPause() }

    /** Android allows reading the clipboard only with focus. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        lifecycleScope.launch {
            // Opening the app may have just started the connection.
            withTimeoutOrNull(5_000) { nearlane.link.state.first { it.link is Link.Connected } } ?: return@launch
            nearlane.clipboard.syncIfRecent()
        }
    }

    override fun onStart() {
        super.onStart()
        nearlane.access.refresh()
        // Access to the picture may have just been allowed.
        nearlane.wallpaper.refresh()
        nearlane.photos.refreshAccess()
        ConnectionService.start(this)
    }
}
