package com.omnimonitor.app.telemetry.firewall

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Lightweight local VPN firewall that drops traffic for user-selected packages, or answers DNS questions
 * for blocked names itself and passes the others on.
 */
class LocalFirewallVpnService : VpnService() {
    private var tunInterface: ParcelFileDescriptor? = null
    private var wakePipeRead: FileDescriptor? = null
    private var wakePipeWrite: FileDescriptor? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelLock = Mutex()
    private var readerJob: Job? = null
    private var watchJob: Job? = null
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
            _state
                .map { Triple(it.blockedPackages, it.gamingDomainPackEnabled, it.dnsSinkholeMode) }
                .distinctUntilChanged()
                .drop(1)
                .collect { if (_state.value.isActive) rebuildTunnel() }
        }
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
        super.onRevoke()
    }

    override fun onDestroy() {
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
            .setContentTitle("OmniMonitor Local Firewall")
            .setContentText("Filtering selected apps locally")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(4202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(4202, notif)
        }
    }

    private suspend fun rebuildTunnel() = tunnelLock.withLock {
        closeTunnel()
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
        if (tun == null) {
            // Nothing to do, or the VPN permission went to another app.
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return@withLock
        }
        tunInterface = tun
        val pipe = runCatching { Os.pipe() }.getOrNull()
        wakePipeRead = pipe?.getOrNull(0)
        wakePipeWrite = pipe?.getOrNull(1)
        val wake = wakePipeRead
        readerJob = scope.launch { readPackets(tun, wake, dropAll = plan is TunnelPlan.BlockApps) }
    }

    private fun newBuilder(plan: TunnelPlan): Builder? {
        val builder = Builder()
            .setSession("OmniMonitor Firewall")
            .addAddress("10.0.0.2", 32)
            .addAddress("fd00:1::2", 128)
        when (plan) {
            TunnelPlan.DnsOnly -> {
                builder.addDnsServer("10.0.0.1").addRoute("10.0.0.1", 32)
                builder.addDnsServer("fd00:1::1").addRoute("fd00:1::1", 128)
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

    /** Wakes the reader and waits for it, so it can never read from a descriptor number that was used again. */
    private suspend fun closeTunnel() {
        val reader = readerJob
        readerJob = null
        reader?.cancel()
        wakePipeWrite?.let { w -> runCatching { Os.write(w, byteArrayOf(1), 0, 1) } }
        if (reader != null) withTimeoutOrNull(1_000L) { reader.join() }
        wakePipeWrite?.let { runCatching { Os.close(it) } }
        wakePipeRead?.let { runCatching { Os.close(it) } }
        wakePipeWrite = null
        wakePipeRead = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        forwarder.clearCache()
    }

    private fun stopFirewall() {
        runBlocking { withTimeoutOrNull(2_000L) { tunnelLock.withLock { closeTunnel() } } }
        _state.update { it.copy(isActive = false) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private suspend fun readPackets(tun: ParcelFileDescriptor, wakeRead: FileDescriptor?, dropAll: Boolean) {
        val job = kotlinx.coroutines.currentCoroutineContext()
        val input = FileInputStream(tun.fileDescriptor)
        val output = FileOutputStream(tun.fileDescriptor)
        val buffer = ByteArray(32767)
        fun send(packet: ByteArray) {
            // An answer can arrive after the tunnel was replaced. The write then fails, which is fine.
            if (tunInterface === tun) synchronized(output) { runCatching { output.write(packet) } }
        }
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
            if (len <= 0) continue
            val log = DnsPackets.parse(buffer, len, ::isBlockedName) ?: continue
            val tracker = log.isTrackerMatch && config(this).blockTrackers
            if (log.protocol == "UDP" && log.destPort == 53) {
                if (log.isGamingDomainMatch || tracker) {
                    DnsPackets.nxdomain(buffer, len)?.let(::send)
                    log.dnsQuery?.let { name -> if (log.isGamingDomainMatch) DnsDomainRuleRegistry.onNameBlocked?.invoke(name) }
                } else if (!dropAll) {
                    val request = buffer.copyOf(len)
                    DnsPackets.dnsPayload(request, len)?.let { query ->
                        forwarder.forward(query) { answer -> send(DnsPackets.answer(request, answer)) }
                    }
                }
            }
            _state.update { s ->
                s.copy(recentLogs = (listOf(log.copy(isTrackerMatch = tracker)) + s.recentLogs).take(100))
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
        }.getOrNull().orEmpty().filterNot { it.hostAddress in OWN_ADDRESSES }
        return own + FALLBACK_SERVER
    }

    private fun usesFixedPrivateDns(): Boolean = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        underlyingNetwork()?.let { cm.getLinkProperties(it)?.privateDnsServerName } != null
    }.getOrDefault(false)

    companion object {
        const val ACTION_START = "com.omnimonitor.app.FIREWALL_START"
        const val ACTION_STOP = "com.omnimonitor.app.FIREWALL_STOP"

        private val OWN_ADDRESSES = setOf("10.0.0.1", "fd00:1::1", "fd00:1:0:0:0:0:0:1")
        private val FALLBACK_SERVER: InetAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))

        private val _state = MutableStateFlow(FirewallState())
        val state: StateFlow<FirewallState> = _state.asStateFlow()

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
                if (prepare(context) != null) return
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
