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

/** Finds Macs through the platform's Bonjour support. Results are hints: TLS pinning decides who is trusted. */
@Suppress("DEPRECATION") // resolveService is the only resolver on API 29 to 33 and still works above.
class Discovery(context: Context, private val log: EventLog, private val onFound: (String, Endpoint) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    @Synchronized fun start() {
        if (listener != null) return
        listener = Listener().also { nsd.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, it) }
    }

    @Synchronized fun stop() {
        listener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: IllegalArgumentException) { /* never started */ } }
        listener = null
        waiting.clear()
    }

    /** Asks the network again. Android otherwise keeps the address it found first. */
    @Synchronized fun restart() { if (listener != null) { stop(); start() } }

    /** Older Android versions can only resolve one service at a time. */
    @Synchronized private fun resolveNext() {
        if (resolving) return
        val service = waiting.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(service, object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) {
                val addresses = if (Build.VERSION.SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)
                addresses.firstOrNull { it is Inet4Address }?.hostAddress?.let { onFound(info.serviceName, Endpoint(it, info.port)) }
                done()
            }
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) { log.add(Event.DISCOVERY_FAILED, Key.CODE of error); done() }
        })
    }

    @Synchronized private fun done() { resolving = false; resolveNext() }

    private inner class Listener : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            if (!info.serviceName.startsWith("Nearlane-")) return
            synchronized(this@Discovery) { waiting.addLast(info) }
            resolveNext()
        }
        override fun onServiceLost(info: NsdServiceInfo) = Unit
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) {
            log.add(Event.DISCOVERY_FAILED, Key.CODE of error)
            synchronized(this@Discovery) { if (listener === this) listener = null }
        }
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }
}
