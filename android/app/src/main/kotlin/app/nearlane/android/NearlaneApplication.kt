package app.nearlane.android

import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import app.nearlane.core.Event
import app.nearlane.core.EventLog
import app.nearlane.core.FileRelay
import app.nearlane.core.LinkManager
import app.nearlane.core.NotificationRelay
import app.nearlane.core.Permits
import app.nearlane.core.PhoneActions
import app.nearlane.core.PhotoRelay
import app.nearlane.core.TextStorage
import app.nearlane.core.ToolRelay
import app.nearlane.core.VideoRelay
import app.nearlane.core.WallpaperRelay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.Socket

class NearlaneApplication : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var log: EventLog private set
    lateinit var background: BackgroundHealth private set
    lateinit var retry: RetryAlarm private set
    lateinit var setup: Setup private set
    lateinit var network: LocalNetwork private set
    lateinit var link: LinkManager private set
    lateinit var notifications: NotificationRelay private set
    lateinit var access: NotificationAccess private set
    lateinit var permits: Permits private set
    lateinit var tools: ToolRelay private set
    lateinit var clipboard: PhoneClipboard private set
    lateinit var received: ReceivedTexts private set
    lateinit var ringer: Ringer private set
    lateinit var sound: PhoneSound private set
    lateinit var apps: PhoneApps private set
    lateinit var files: FileRelay private set
    lateinit var photos: PhonePhotos private set
    val wallpapers = WallpaperRelay()
    lateinit var wallpaper: PhoneWallpaper private set
    val videoRelay = VideoRelay()
    lateinit var video: PhoneVideo private set

    override fun onCreate() {
        super.onCreate()
        log = EventLog(File(filesDir, "events.log"))
        log.add(Event.APP_STARTED)
        background = BackgroundHealth(this, log)
        background.processStarted()
        retry = RetryAlarm(this)
        network = LocalNetwork(this)
        apps = PhoneApps(this)
        notifications = NotificationRelay(PreferencesStorage(this, "muted"), apps)
        access = NotificationAccess(this, log) { notifications.setAccess(false) }
        val identity = IdentityStore.loadOrCreate()
        permits = Permits(PreferencesStorage(this, "permits"))
        tools = ToolRelay(identity.fingerprint.value, PreferencesStorage(this, "clipboard"), permits)
        clipboard = PhoneClipboard(this, tools)
        received = ReceivedTexts(this)
        ringer = Ringer(this) { tools.ringingChanged(false) }
        tools.actions = object : PhoneActions {
            override fun setClipboard(text: String) = clipboard.set(text)
            override fun showReceived(text: String) = received.add(text)
            override fun ring(on: Boolean): Boolean { if (on) return ringer.start(); ringer.stop(); return false }
            override suspend fun setSound(mode: String?, doNotDisturb: Boolean?) = sound.set(mode, doNotDisturb)
        }
        sound = PhoneSound(this, tools::setSound)
        sound.start()
        wallpaper = PhoneWallpaper(this, wallpapers, PreferencesStorage(this, "wallpaper"), scope)
        wallpaper.start()
        SharedFile.deleteLeftovers(this)
        files = FileRelay(DownloadsStore(this))
        TransferNotices(this, files, scope)
        photos = PhonePhotos(this)
        val photoRelay = PhotoRelay(files, photos)
        photos.relay = photoRelay
        photos.start()
        video = PhoneVideo(this, videoRelay, log, scope)
        videoRelay.source = video
        link = LinkManager(
            scope, identity, PreferencesStorage(this, "trust"), deviceName(), BuildConfig.VERSION_NAME,
            features = listOf(notifications, tools, wallpapers, files, photoRelay, videoRelay),
            network = network, log = log, sleep = retry::sleep,
            newSocket = { network.current?.socketFactory?.createSocket() ?: Socket() }, permits = permits,
        )
        // The Mac shows what is switched off, and looks again when photos come back.
        scope.launch { permits.blocked.drop(1).collect { tools.permitsChanged(); photoRelay.changed() } }
        setup = Setup(this, files, scope)
        // Pairing just succeeded, so bring up the service that keeps the connection alive.
        scope.launch {
            link.state.map { it.trust.mac?.fingerprint }.distinctUntilChanged().filter { it != null }
                .collect { ConnectionService.start(this@NearlaneApplication) }
        }
        scope.launch {
            link.state.map { it.trust.mac?.fingerprint }.distinctUntilChanged().filter { it == null }.collect { wallpapers.clear() }
        }
    }

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
}

val Context.nearlane get() = applicationContext as NearlaneApplication

/** Holds pins and preferences, not secrets. App-private and excluded from backup. */
private class PreferencesStorage(context: Context, private val name: String) : TextStorage {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun read(): String? = prefs.getString(name, null)
    override fun write(text: String) {
        if (!prefs.edit().putString(name, text).commit()) throw IOException("Could not save $name")
    }
}
