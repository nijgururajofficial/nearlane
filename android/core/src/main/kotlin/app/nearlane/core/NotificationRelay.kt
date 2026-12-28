package app.nearlane.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.channels.Channel as Queue

/** Acts on real notifications. Implemented by the Android listener. */
interface NotificationSource {
    fun dismiss(key: String)
    fun act(key: String, action: String, text: String?): ActionStatus
}

/** The phone's apps. Works without notification access. */
interface AppCatalog {
    /** Apps a person would recognise. May take a moment, because it prepares their icons. */
    fun list(): List<AppInfo>
    fun name(packageName: String): String
    /** PNG for a hash used in [NotificationPosted.icon] or [AppInfo.icon]. */
    fun icon(hash: String): ByteArray?
}

enum class ActionStatus(val wire: String) { DONE("done"), GONE("gone"), FAILED("failed") }

/**
 * Sends the phone's current notifications to the Mac and carries out what the Mac asks for.
 *
 * Muted apps are filtered here, so their content never leaves the phone. Nothing is queued while disconnected:
 * a new session starts by sending whatever is still showing.
 */
class NotificationRelay(private val storage: TextStorage, private val apps: AppCatalog? = null) : SessionFeature {
    @Volatile var source: NotificationSource? = null

    private val current = LinkedHashMap<String, NotificationPosted>()
    /** Null until Android has told us either way, so the Mac is not told "off" while the phone is starting up. */
    private var access: Boolean? = null
    private var outbox: Queue<Envelope>? = null
    private val _muted = MutableStateFlow(load())
    val muted: StateFlow<List<MutedApp>> = _muted.asStateFlow()

    private fun load(): List<MutedApp> = storage.read()?.let {
        try { Protocol.json.decodeFromString(mutedSerializer, it) } catch (_: IllegalArgumentException) { null }
    } ?: emptyList()

    private fun isMuted(packageName: String) = _muted.value.any { it.packageName == packageName }
    private fun visible() = current.values.filterNot { isMuted(it.packageName) }
    private fun state() = Envelope.of(
        MessageType.NOTIFICATION_STATE, NotificationState(access == true, visible().map { it.key }, _muted.value),
    )

    @Synchronized fun setAccess(on: Boolean) {
        if (access == on) return
        access = on
        if (!on) current.clear()
        outbox?.trySend(state())
    }

    /** Replaces everything known, after the listener (re)connects. */
    @Synchronized fun reset(showing: List<NotificationPosted>) {
        access = true
        current.clear()
        showing.forEach { current[it.key] = it }
        outbox?.let(::sendAll)
    }

    @Synchronized fun posted(n: NotificationPosted) {
        // Apps often repost without changing anything a person can see.
        val before = current.put(n.key, n)
        if (before != null && before.copy(postedAt = n.postedAt, silent = n.silent) == n) return
        if (!isMuted(n.packageName)) outbox?.trySend(Envelope.of(MessageType.NOTIFICATION_POSTED, n))
    }

    @Synchronized fun removed(key: String) {
        val gone = current.remove(key) ?: return
        if (!isMuted(gone.packageName)) outbox?.trySend(Envelope.of(MessageType.NOTIFICATION_REMOVED, NotificationKey(key)))
    }

    fun setMuted(packageName: String, app: String, muted: Boolean) = setMuted(listOf(MutedApp(packageName, app)), muted)

    @Synchronized fun setMuted(apps: List<MutedApp>, muted: Boolean) {
        val changing = apps.distinctBy { it.packageName }.filter { isMuted(it.packageName) != muted }
        if (changing.isEmpty()) return
        val names = changing.map { it.packageName }.toSet()
        val next = _muted.value.filter { it.packageName !in names } + if (muted) changing else emptyList()
        storage.write(Protocol.json.encodeToString(mutedSerializer, next))
        _muted.value = next
        // Unmuting should bring back what is still showing, so send everything again. The Mac skips repeats.
        outbox?.let(::sendAll)
    }

    private fun sendAll(queue: Queue<Envelope>) {
        if (access == null) return
        queue.trySend(state())
        visible().sortedBy { it.postedAt }.forEach { queue.trySend(Envelope.of(MessageType.NOTIFICATION_POSTED, it)) }
    }

    // Session

    override val handles = setOf(
        MessageType.NOTIFICATION_DISMISS, MessageType.NOTIFICATION_ACTION, MessageType.NOTIFICATION_MUTE, MessageType.ICON_GET,
        MessageType.APPS_LIST, MessageType.APPS_MUTE,
    )

    /** Ids of `apps.list` messages waiting for an answer. */
    private val listing = Queue<String>(Queue.CONFLATED)

    override suspend fun session(send: Outbox) = coroutineScope {
        val queue = Queue<Envelope>(Queue.UNLIMITED)
        listing.tryReceive() // A request from an earlier connection.
        // Preparing every app's icon takes a while, so it must not hold up the connection.
        launch(Dispatchers.IO) {
            for (id in listing) send(Envelope.of(MessageType.APPS_LIST_RESULT, AppsListResult(listApps()), id))
        }
        synchronized(this@NotificationRelay) { outbox = queue; sendAll(queue) }
        try { for (message in queue) send(message) } finally {
            synchronized(this@NotificationRelay) { if (outbox === queue) outbox = null }
        }
    }

    private fun listApps(): List<AppInfo> {
        val found = apps?.list().orEmpty()
        val known = found.map { it.packageName }.toSet()
        // A muted app that is hidden or uninstalled must still be possible to unmute.
        return found + _muted.value.filter { it.packageName !in known }.map { AppInfo(it.packageName, it.app) }
    }

    private fun name(packageName: String) =
        synchronized(this) { current.values.lastOrNull { it.packageName == packageName }?.app } ?: apps?.name(packageName) ?: packageName

    override suspend fun handle(message: Envelope): Envelope? = when (message.knownType) {
        MessageType.NOTIFICATION_DISMISS -> {
            val key = message.body<NotificationKey>().key
            if (mayTouch(key)) source?.dismiss(key)
            null
        }
        MessageType.NOTIFICATION_ACTION -> {
            val request = message.body<NotificationAction>()
            val offered = synchronized(this) { current[request.key]?.actions?.any { it.id == request.action } == true }
            val status = if (!offered || !mayTouch(request.key)) ActionStatus.GONE
                else source?.act(request.key, request.action, request.text) ?: ActionStatus.FAILED
            Envelope.of(MessageType.NOTIFICATION_RESULT, NotificationResult(status.wire), message.id)
        }
        MessageType.NOTIFICATION_MUTE -> {
            val request = message.body<NotificationMute>()
            setMuted(request.packageName, name(request.packageName), request.muted)
            null
        }
        MessageType.APPS_LIST -> { listing.trySend(message.id); null }
        MessageType.APPS_MUTE -> {
            val request = message.body<AppsMute>()
            setMuted(request.packageNames.map { MutedApp(it, name(it)) }, request.muted)
            null
        }
        MessageType.ICON_GET -> {
            val hash = message.body<IconGet>().hash
            Envelope.of(MessageType.ICON_DATA, IconData(hash, apps?.icon(hash)?.base64Url().orEmpty()), message.id)
        }
        else -> null
    }

    /** The Mac can only act on notifications it was sent. */
    @Synchronized private fun mayTouch(key: String) = current[key]?.let { !isMuted(it.packageName) } == true

    private companion object { val mutedSerializer = ListSerializer(MutedApp.serializer()) }
}
