package com.omnimonitor.app.telemetry.firewall

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import com.omnimonitor.app.core.dns.DnsDomainRuleRegistry
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

data class FirewallPacketLog(
    val timestampMs: Long,
    val protocol: String,
    val destIp: String,
    val destPort: Int,
    val dnsQuery: String? = null,
    val isTrackerMatch: Boolean = false,
    val isGamingDomainMatch: Boolean = false
)

data class FirewallState(
    val isActive: Boolean = false,
    val blockedPackages: Set<String> = emptySet(),
    val gamingDomainPackEnabled: Boolean = false,
    val dnsSinkholeMode: Boolean = false,
    /** Apps are being blocked, which needs the tunnel for itself, so names are not filtered meanwhile. */
    val dnsSinkholePaused: Boolean = false,
    /** Private DNS is set to a fixed provider. Those lookups are encrypted and never reach the sinkhole. */
    val bypassedByPrivateDns: Boolean = false,
    val recentLogs: List<FirewallPacketLog> = emptyList()
)

/**
 * The tunnel's own addresses. They come from the range for carrier NAT (100.64.0.0/10), because home routers use the
 * private ranges, and a router with the address of the tunnel would be out of reach.
 */
internal object TunnelAddresses {
    const val PHONE_V4 = "100.127.0.2"
    const val DNS_V4 = "100.127.0.1"
    const val PHONE_V6 = "fd00:127::2"
    const val DNS_V6 = "fd00:127::1"

    private val own by lazy { setOf(InetAddress.getByName(DNS_V4), InetAddress.getByName(DNS_V6)) }

    fun isOwn(address: InetAddress): Boolean = address in own
}

/** Why the filter does nothing although it is switched on. */
enum class FirewallProblem {
    /** Another VPN took Android's only slot, or the VPN was turned off in Android's settings. */
    REVOKED,

    /** Private DNS uses a fixed provider, so names go around the filter. */
    BYPASSED
}

/** How the service presents itself. Each app sets its own words. */
data class FirewallNotice(val title: String, val text: String)

/**
 * Lightweight local VPN firewall that drops traffic for user-selected packages, or answers DNS questions
 * for blocked names itself and passes the others on.
 */
class LocalFirewallVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reader = TunnelReader(scope)
    private var watchJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val forwarder = DnsForwarder(
        scope = scope,
        servers = ::upstreamServers,
        prepareUdp = { socket -> protect(socket); underlyingNetwork()?.let { runCatching { it.bindSocket(socket) } } },
        prepareTcp = { socket -> protect(socket); underlyingNetwork()?.let { runCatching { it.bindSocket(socket) } } }
    )

    override fun onCreate() {
        super.onCreate()
        config(this)
        watchJob = scope.launch {
            rebuildReasons(_state, _policyEpoch).collect {
                if (_state.value.isActive) {
                    forwarder.clearCache()
                    rebuildTunnel()
                }
            }
        }
        watchPrivateDns()
    }

    /** Private DNS can be changed at any time, also by a child, and the tunnel does not notice. */
    private fun watchPrivateDns() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = checkPrivateDns()
        }
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    private fun checkPrivateDns() {
        if (!isFilteringNames()) return
        val bypassed = usesFixedPrivateDns()
        val before = _state.getAndUpdate { it.copy(bypassedByPrivateDns = bypassed) }.bypassedByPrivateDns
        if (before != bypassed) reportHealth(bypassed)
    }

    private fun isFilteringNames() = _state.value.run { isActive && dnsSinkholeMode && !dnsSinkholePaused }

    private fun reportHealth(bypassed: Boolean) {
        onHealthChanged?.invoke(applicationContext, if (bypassed) FirewallProblem.BYPASSED else null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            updateConfig(this) { it.copy(enabled = false) }
            stopFirewall()
            return START_NOT_STICKY
        }
        // A null intent means that Android restarted the service, which continues with the saved configuration.
        startForegroundVpn()
        if (intent != null) updateConfig(this) { it.copy(enabled = true) }
        if (!config(this).enabled) {
            stopFirewall()
            return START_NOT_STICKY
        }
        scope.launch { rebuildTunnel() }
        return START_STICKY
    }

    override fun onRevoke() {
        stopFirewall()
        // The owner's switch goes through ACTION_STOP, so this is always somebody or something else.
        onHealthChanged?.invoke(applicationContext, FirewallProblem.REVOKED)
        super.onRevoke()
    }

    override fun onDestroy() {
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        stopFirewall()
        watchJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundVpn() {
        val channelId = "omnimonitor_vpn"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm?.getNotificationChannel(channelId) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(channelId, "Local Firewall VPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(4202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(4202, notif)
        }
    }

    private suspend fun rebuildTunnel() = reader.replace {
        val plan = TunnelPlan.of(config(this), packageName, ::isInstalled)
        val tun = when (plan) {
            TunnelPlan.Off -> null
            else -> runCatching { newBuilder(plan)?.establish() }.getOrNull()
        }
        _state.update {
            it.copy(
                isActive = tun != null,
                dnsSinkholePaused = plan is TunnelPlan.BlockApps && it.dnsSinkholeMode,
                bypassedByPrivateDns = plan == TunnelPlan.DnsOnly && usesFixedPrivateDns()
            )
        }
        if (tun == null && plan != TunnelPlan.Off) {
            onHealthChanged?.invoke(applicationContext, FirewallProblem.REVOKED)
        } else if (plan == TunnelPlan.DnsOnly) {
            reportHealth(_state.value.bypassedByPrivateDns)
        }
        if (tun == null) {
            // Nothing to do, or the VPN permission went to another app.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            null
        } else {
            VpnSession(tun, dropAll = plan is TunnelPlan.BlockApps)
        }
    }

    private fun newBuilder(plan: TunnelPlan): Builder? {
        val builder = Builder()
            .setSession(notice.title)
            // Otherwise Android calls every network metered while the VPN is up, and holds back updates and backups on Wi-Fi.
            .setMetered(false)
            .addAddress(TunnelAddresses.PHONE_V4, 32)
            .addAddress(TunnelAddresses.PHONE_V6, 128)
        when (plan) {
            TunnelPlan.DnsOnly -> {
                builder.addDnsServer(TunnelAddresses.DNS_V4).addRoute(TunnelAddresses.DNS_V4, 32)
                builder.addDnsServer(TunnelAddresses.DNS_V6).addRoute(TunnelAddresses.DNS_V6, 128)
                runCatching { builder.addDisallowedApplication(packageName) }
            }
            is TunnelPlan.BlockApps -> {
                val added = plan.packages.count { pkg -> runCatching { builder.addAllowedApplication(pkg) }.isSuccess }
                if (added == 0) return null // Uninstalled a moment ago. See TunnelPlan.of.
                builder.addRoute("0.0.0.0", 0).addRoute("::", 0)
            }
            TunnelPlan.Off -> return null
        }
        return builder
    }

    private fun isInstalled(pkg: String): Boolean = try {
        packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun stopFirewall() {
        runBlocking { withTimeoutOrNull(2_000L) { reader.stop() } }
        _state.update { it.copy(isActive = false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private inner class VpnSession(private val tun: ParcelFileDescriptor, private val dropAll: Boolean) : TunnelSession {
        private val pipe = runCatching { Os.pipe() }.getOrNull()
        private val wakeRead: FileDescriptor? = pipe?.getOrNull(0)
        private val wakeWrite: FileDescriptor? = pipe?.getOrNull(1)
        private val output = FileOutputStream(tun.fileDescriptor)
        private var closed = false

        override fun wake() {
            wakeWrite?.let { w -> runCatching { Os.write(w, byteArrayOf(1), 0, 1) } }
        }

        override fun close() {
            synchronized(output) {
                closed = true
                runCatching { tun.close() }
            }
            wakeWrite?.let { runCatching { Os.close(it) } }
            wakeRead?.let { runCatching { Os.close(it) } }
            forwarder.clearCache()
        }

        /** An answer can arrive after the tunnel was replaced. It is dropped then. */
        private fun send(packet: ByteArray) {
            synchronized(output) { if (!closed) runCatching { output.write(packet) } }
        }

        override suspend fun read() {
            val job = currentCoroutineContext()
            val input = FileInputStream(tun.fileDescriptor)
            val buffer = ByteArray(32767)
            while (job.isActive) {
                if (wakeRead != null) {
                    val pfdTun = StructPollfd().apply {
                        fd = tun.fileDescriptor
                        events = OsConstants.POLLIN.toShort()
                    }
                    val pfdWake = StructPollfd().apply {
                        fd = wakeRead
                        events = OsConstants.POLLIN.toShort()
                    }
                    val ready = runCatching { Os.poll(arrayOf(pfdTun, pfdWake), -1) }.getOrDefault(-1)
                    if (ready <= 0 || (pfdWake.revents.toInt() and (OsConstants.POLLIN or OsConstants.POLLHUP)) != 0) {
                        break
                    }
                }
                val len = try {
                    input.read(buffer)
                } catch (_: Exception) {
                    break
                }
                if (len > 0) handle(buffer, len)
            }
        }

        private fun handle(buffer: ByteArray, len: Int) {
            val log = DnsPackets.parse(buffer, len, ::isBlockedName) ?: return
            val blockTrackers = config(this@LocalFirewallVpnService).blockTrackers
            when (DnsVerdict.of(log, blockTrackers, dropAll)) {
                DnsVerdict.REFUSE -> {
                    DnsPackets.nxdomain(buffer, len)?.let(::send)
                    log.dnsQuery?.let { name -> if (log.isGamingDomainMatch) DnsDomainRuleRegistry.onNameBlocked?.invoke(name) }
                }
                DnsVerdict.FORWARD -> {
                    val request = buffer.copyOf(len)
                    DnsPackets.dnsPayload(request, len)?.let { query ->
                        forwarder.forward(query) { answer -> send(DnsPackets.answer(request, answer)) }
                    }
                }
                DnsVerdict.DROP -> Unit
            }
            _state.update { s ->
                val shown = log.copy(isTrackerMatch = log.isTrackerMatch && blockTrackers)
                s.copy(recentLogs = (listOf(shown) + s.recentLogs).take(100))
            }
        }
    }

    private fun isBlockedName(name: String): Boolean = _state.value.gamingDomainPackEnabled &&
        (DnsDomainRuleRegistry.customDomainMatcher?.invoke(name) == true || DnsBlocklist.isEncryptedDnsHost(name))

    /** This app is outside the tunnel, so its active network is the real one. */
    private fun underlyingNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.activeNetwork?.takeIf {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        }
    }

    private fun upstreamServers(): List<InetAddress> {
        val own = runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            underlyingNetwork()?.let { cm.getLinkProperties(it)?.dnsServers }
        }.getOrNull().orEmpty().filterNot(TunnelAddresses::isOwn)
        return own + FALLBACK_SERVER
    }

    private fun usesFixedPrivateDns(): Boolean = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        underlyingNetwork()?.let { cm.getLinkProperties(it)?.privateDnsServerName } != null
    }.getOrDefault(false)

    companion object {
        const val ACTION_START = "com.omnimonitor.app.FIREWALL_START"
        const val ACTION_STOP = "com.omnimonitor.app.FIREWALL_STOP"

        private val FALLBACK_SERVER: InetAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))

        @Volatile
        var notice = FirewallNotice("OmniMonitor Local Firewall", "Filtering selected apps locally")

        /** Called with the problem, or with null while names are filtered. The owner's own switch is no problem. */
        @Volatile
        var onHealthChanged: ((Context, FirewallProblem?) -> Unit)? = null

        private val _state = MutableStateFlow(FirewallState())
        val state: StateFlow<FirewallState> = _state.asStateFlow()

        private val _policyEpoch = MutableStateFlow(0L)

        /**
         * One value for each change that needs a new tunnel. A policy change matters only while names are filtered:
         * otherwise a new tunnel would cut every open connection for nothing.
         */
        internal fun rebuildReasons(state: Flow<FirewallState>, policyEpoch: Flow<Long>): Flow<Any> =
            combine(state, policyEpoch) { s, epoch ->
                listOf(s.blockedPackages, s.gamingDomainPackEnabled, s.dnsSinkholeMode, if (s.dnsSinkholeMode) epoch else 0L)
            }.distinctUntilChanged().drop(1)

        /** Clears DNS cache and rebuilds the tunnel when policy changes (e.g. Parent Mode / Adult Session). */
        fun notifyPolicyChanged() {
            _policyEpoch.value += 1L
        }

        @Volatile
        private var loaded: FirewallConfig? = null

        /** The saved configuration. The first call also puts it into [state]. */
        fun config(context: Context): FirewallConfig = loaded ?: synchronized(this) {
            loaded ?: FirewallConfigStore.load(context).also(::publish)
        }

        private fun publish(config: FirewallConfig) {
            loaded = config
            _state.update {
                it.copy(
                    blockedPackages = config.blockedPackages,
                    gamingDomainPackEnabled = config.gamingDomainPackEnabled,
                    dnsSinkholeMode = config.dnsSinkholeMode
                )
            }
        }

        /** Changes and saves the configuration. A running tunnel follows by itself. */
        fun updateConfig(context: Context, change: (FirewallConfig) -> FirewallConfig) = synchronized(this) {
            val updated = change(config(context))
            FirewallConfigStore.save(context, updated)
            publish(updated)
        }

        fun toggleBlockedPackage(context: Context, packageName: String) = updateConfig(context) {
            it.copy(
                blockedPackages = if (packageName in it.blockedPackages) {
                    it.blockedPackages - packageName
                } else {
                    it.blockedPackages + packageName
                }
            )
        }

        fun setDnsSinkholeMode(context: Context, enabled: Boolean) =
            updateConfig(context) { it.copy(dnsSinkholeMode = enabled) }

        /** Starts the service again after a restart of the phone or the app, if it was on and is still allowed to run. */
        fun resumeIfEnabled(context: Context) {
            if (!config(context).enabled || _state.value.isActive) return
            runCatching {
                if (prepare(context) != null) {
                    onHealthChanged?.invoke(context.applicationContext, FirewallProblem.REVOKED)
                    return
                }
                val intent = Intent(context, LocalFirewallVpnService::class.java).setAction(ACTION_START)
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            }
        }

        @androidx.annotation.VisibleForTesting
        internal fun forgetLoadedConfigForTest() {
            loaded = null
            _state.value = FirewallState()
        }
    }
}
