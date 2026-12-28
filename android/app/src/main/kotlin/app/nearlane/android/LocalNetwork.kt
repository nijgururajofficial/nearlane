package app.nearlane.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import app.nearlane.core.Endpoint
import app.nearlane.core.Event
import app.nearlane.core.EventLog
import app.nearlane.core.Fact.Companion.of
import app.nearlane.core.Key
import app.nearlane.core.LocalLink
import app.nearlane.core.Protocol
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress

/** Tracks the current Wi-Fi or Ethernet network. Works for routers without internet access. */
class LocalNetwork(context: Context) : LocalLink {
    @Volatile var current: Network? = null
        private set
    /** Wi-Fi strength, or null when unknown. */
    @Volatile var signalDbm: Int? = null
        private set
    @Volatile var kind = "none"
        private set
    /** Another network, no network, or a new address on the same one. */
    @Volatile var onChange: (() -> Unit)? = null
    /** Android says what kind of network it is a moment after announcing it. */
    @Volatile var onKind: (() -> Unit)? = null
    /** Every usable network, oldest first. Callbacks all arrive on one thread. */
    private val networks = LinkedHashMap<Network, List<LinkAddress>>()
    @Volatile private var addresses: List<LinkAddress> = emptyList()

    override val online get() = current != null

    override fun reaches(host: String): Boolean {
        // Hosts are numeric addresses, so this looks nothing up.
        val target = try { InetAddress.getByName(host).address } catch (_: IOException) { return false }
        return addresses.any { own ->
            val mine = own.address.address
            mine.size == target.size && (0 until own.prefixLength).all { bit ->
                val mask = 0x80 shr (bit % 8)
                (mine[bit / 8].toInt() and mask) == (target[bit / 8].toInt() and mask)
            }
        }
    }

    init {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { networks.putIfAbsent(network, emptyList()); use(network) }
            override fun onLost(network: Network) {
                networks.remove(network)
                if (network == current) use(networks.keys.lastOrNull())
            }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val before = networks.put(network, properties.linkAddresses.filter { it.address is Inet4Address }).orEmpty()
                if (network != current) return
                addresses = networks[network].orEmpty()
                // The router can hand out another address without the network itself changing.
                if (before.isNotEmpty() && before.toSet() != addresses.toSet()) onChange?.invoke()
            }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network != current) return
                val before = kind
                kind = if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "wifi" else "ethernet"
                signalDbm = capabilities.signalStrength.takeIf { it != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED }
                if (kind != before) onKind?.invoke()
            }
        })
    }

    private fun use(network: Network?) {
        if (network == current) return
        addresses = networks[network].orEmpty()
        current = network
        if (network == null) { kind = "none"; signalDbm = null }
        onChange?.invoke()
    }
}

/**
 * Finds Macs through the platform's Bonjour support. Results are hints: TLS pinning decides who is trusted.
 * Android can refuse to start or stop answering without a word, so whoever wants results calls [restart] now and then.
 */
@Suppress("DEPRECATION") // resolveService is the only resolver on API 29 to 33 and still works above.
class Discovery(
    context: Context, private val log: EventLog, private val onFound: (String, Endpoint) -> Unit, private val onLost: (String) -> Unit,
) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val waiting = LinkedHashMap<String, NsdServiceInfo>()
    /** The one being resolved. An answer to an earlier one must not start the next. */
    private var resolving: Any? = null
    private var listener: NsdManager.DiscoveryListener? = null
    private var wanted = false
    /** Android refused to look the last time it was asked. */
    @Volatile var failing = false
        private set

    @Synchronized fun start() {
        wanted = true
        if (listener != null) return
        val new = Listener()
        listener = new
        // It throws when an app has asked for too much, and on some phones when Wi-Fi is just coming up.
        try { nsd.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, new) } catch (e: RuntimeException) {
            log.add(Event.DISCOVERY_FAILED, Key.ERROR of e)
            failing = true
            listener = null
        }
    }

    @Synchronized fun stop() { wanted = false; end() }

    private fun end() {
        listener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) { /* never started */ } }
        listener = null
        waiting.clear()
        // Android sometimes never answers. Without this, nothing would be resolved again.
        resolving = null
    }

    /** Asks the network again, also after a failure. Android otherwise keeps the address it found first. */
    @Synchronized fun restart() { if (wanted) { end(); start() } }

    /** Older Android versions can only resolve one service at a time. */
    @Synchronized private fun resolveNext() {
        if (resolving != null) return
        val name = waiting.keys.firstOrNull() ?: return
        val service = waiting.remove(name) ?: return
        val mine = Any()
        resolving = mine
        try {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                    addresses.firstOrNull { it is Inet4Address }?.hostAddress?.let { onFound(info.serviceName, Endpoint(it, info.port)) }
                    done(mine)
                }
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) { log.add(Event.DISCOVERY_FAILED, Key.CODE of error); done(mine) }
            })
        } catch (e: RuntimeException) {
            log.add(Event.DISCOVERY_FAILED, Key.ERROR of e)
            resolving = null
        }
    }

    @Synchronized private fun done(one: Any) { if (resolving === one) { resolving = null; resolveNext() } }

    private inner class Listener : NsdManager.DiscoveryListener {
        private fun isCurrent() = synchronized(this@Discovery) { listener === this }

        override fun onServiceFound(info: NsdServiceInfo) {
            if (!info.serviceName.startsWith("Nearlane-") || !isCurrent()) return
            synchronized(this@Discovery) {
                // Anyone on the network can announce any number of these.
                if (waiting.size >= MAX_WAITING) waiting.remove(waiting.keys.first())
                waiting[info.serviceName] = info
            }
            resolveNext()
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            if (!isCurrent()) return
            synchronized(this@Discovery) { waiting.remove(info.serviceName) }
            onLost(info.serviceName)
        }
        override fun onDiscoveryStarted(type: String) { failing = false }
        override fun onDiscoveryStopped(type: String) {
            // Not our doing, so the next restart begins afresh.
            synchronized(this@Discovery) { if (listener === this) { listener = null; failing = true } }
        }
        override fun onStartDiscoveryFailed(type: String, error: Int) {
            log.add(Event.DISCOVERY_FAILED, Key.CODE of error)
            synchronized(this@Discovery) { if (listener === this) { listener = null; failing = true } }
        }
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }

    private companion object { const val MAX_WAITING = 16 }
}
