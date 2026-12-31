package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.omnimonitor.app.core.database.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

class PinMismatchException : java.security.cert.CertificateException("Pinned TLS fingerprint mismatch")

enum class P2pSyncState {
    IDLE,
    DISCOVERING,
    CONNECTED_ENCRYPTED,
    SYNCED,
    OFFLINE_FALLBACK
}

data class P2pEnvelope(
    val pairId: String,
    val tokens: List<String>
)

/**
 * Pure-Kotlin bounded frame encoder/decoder for home-Wi-Fi P2P sync.
 */
object P2pSyncProtocol {
    const val HEADER = "OMNI_FRAME_V1"
    const val AUTH_HEADER = "OMNI_FRAME_V2"
    const val MAX_TOKENS = 16
    const val MAX_FRAME_BYTES = 16_384
    const val MAX_FRAME_SKEW_MS = 120_000L

    fun encode(pairId: String, tokens: List<String>): String {
        val safePair = ParentCommandEngine.sanitizeRuleId(pairId)
        val clipped = tokens.take(MAX_TOKENS).map { it.replace("\n", "").replace("\r", "").trim() }.filter { it.isNotEmpty() }
        val sb = StringBuilder()
        sb.append("$HEADER|$safePair|${clipped.size}\n")
        clipped.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }

    fun decode(raw: String): P2pEnvelope? {
        if (raw.length > MAX_FRAME_BYTES) return null
        val lines = raw.trimEnd('\r', '\n').split('\n')
        if (lines.isEmpty()) return null
        val hdr = lines[0].split('|')
        if (hdr.size != 3 || hdr[0] != HEADER) return null
        val pairId = hdr[1]
        val count = hdr[2].toIntOrNull()?.takeIf { it in 0..MAX_TOKENS } ?: return null
        if (lines.size - 1 != count) return null
        val tokens = lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.size != count) return null
        return P2pEnvelope(pairId, tokens)
    }

    fun encodeAuthenticated(
        pairId: String,
        tokens: List<String>,
        secretBytes: ByteArray,
        nowUtcMs: Long
    ): String {
        val safePair = ParentCommandEngine.sanitizeRuleId(pairId)
        val clipped = tokens.take(MAX_TOKENS).map { it.replace("\n", "").replace("\r", "").trim() }.filter { it.isNotEmpty() }
        val body = clipped.joinToString("\n")
        val sig = frameHmacHex(secretBytes, safePair, clipped.size, nowUtcMs, body)
        val sb = StringBuilder()
        sb.append("$AUTH_HEADER|$safePair|${clipped.size}|$nowUtcMs|$sig\n")
        clipped.forEach { sb.append(it).append('\n') }
        return sb.toString()
    }

    fun decodeAuthenticated(
        raw: String,
        secretBytes: ByteArray,
        nowUtcMs: Long,
        maxSkewMs: Long = MAX_FRAME_SKEW_MS
    ): P2pEnvelope? {
        if (raw.length > MAX_FRAME_BYTES || secretBytes.isEmpty()) return null
        val lines = raw.trimEnd('\r', '\n').split('\n')
        if (lines.isEmpty()) return null
        val hdr = lines[0].split('|')
        if (hdr.size != 5 || hdr[0] != AUTH_HEADER) return null
        val pairId = hdr[1]
        val count = hdr[2].toIntOrNull()?.takeIf { it in 0..MAX_TOKENS } ?: return null
        val ts = hdr[3].toLongOrNull() ?: return null
        val sigHex = hdr[4]
        if (kotlin.math.abs(nowUtcMs - ts) > maxSkewMs) return null
        if (lines.size - 1 != count) return null
        val tokens = lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.size != count) return null
        val expected = frameHmacHex(secretBytes, pairId, count, ts, tokens.joinToString("\n"))
        if (!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), sigHex.toByteArray(Charsets.UTF_8))) {
            return null
        }
        return P2pEnvelope(pairId, tokens)
    }

    private fun frameHmacHex(
        secretBytes: ByteArray,
        pairId: String,
        count: Int,
        ts: Long,
        body: String
    ): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(secretBytes, "HmacSHA256"))
        val digest = mac.doFinal("FRAME|$pairId|$count|$ts|$body".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Section 11 P4 / Slice 2: Ephemeral/Keystore-backed TLS 1.3 + NsdManager home-Wi-Fi P2P auto-sync.
 */
class WifiP2pSyncManager(private val context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registeredServiceName: String? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolving = false
    private val resolveTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val activeInfoCallbacks = java.util.concurrent.CopyOnWriteArrayList<Any>()

    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private var executor = Executors.newCachedThreadPool()

    fun startSyncSession(
        onState: (P2pSyncState, String) -> Unit,
        onStatusUpdated: (String) -> Unit = {}
    ) {
        val nsdMgr = nsd ?: run {
            onState(P2pSyncState.OFFLINE_FALLBACK, "Offline QR ready (NSD unavailable)")
            return
        }
        if (running.get()) {
            stopDiscovery()
        }
        running.set(true)
        if (executor.isShutdown) executor = Executors.newCachedThreadPool()

        val pairId = ParentCommandEngine.getPairId(context)
        if (ParentCommandEngine.getRole(context) == DeviceRole.CHILD_MANAGED) {
            enqueueLocalStatusAndApps(pairId)
        }
        val sslServerCtx = createServerTls13Context()
        if (sslServerCtx == null) {
            running.set(false)
            onState(P2pSyncState.OFFLINE_FALLBACK, "Offline QR ready (TLS init unavailable)")
            return
        }

        // 1. Start bounded TLS 1.3 ServerSocket on ephemeral port
        val server = runCatching {
            (sslServerCtx.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
                enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2").filter { it in supportedProtocols }.toTypedArray()
                soTimeout = 2_000
            }
        }.getOrNull()

        if (server == null) {
            running.set(false)
            onState(P2pSyncState.OFFLINE_FALLBACK, "Offline QR ready (socket unavailable)")
            return
        }
        serverSocket = server
        val localPort = server.localPort

        executor.execute {
            while (running.get() && !server.isClosed) {
                val client = runCatching { server.accept() as SSLSocket }.getOrNull() ?: continue
                runInSession { handleIncomingPeer(client, pairId, onState, onStatusUpdated) }
            }
        }

        // 2. Register _omnimonitor._tcp. with pairId metadata + acquire MulticastLock + discover peers
        runCatching {
            multicastLock = wifi?.createMulticastLock("omni_p2p_nsd")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            // Known before Android confirms it, because this phone may find itself first.
            val ownName = "Omni-$pairId-${(System.currentTimeMillis() % 10_000)}"
            registeredServiceName = ownName
            val regInfo = NsdServiceInfo().apply {
                serviceName = ownName
                serviceType = SERVICE_TYPE
                port = localPort
                setAttribute("pairId", pairId)
            }
            val regListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    registeredServiceName = info.serviceName
                }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(arg0: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            registrationListener = regListener
            nsdMgr.registerService(regInfo, NsdManager.PROTOCOL_DNS_SD, regListener)

            val discListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    onState(P2pSyncState.DISCOVERING, "Searching home Wi-Fi…")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (!service.serviceType.contains("_omnimonitor")) return
                    if (service.serviceName == ownName || service.serviceName == registeredServiceName) return
                    resolvePeer(nsdMgr, service, pairId, onState, onStatusUpdated)
                }

                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    running.set(false)
                    onState(P2pSyncState.OFFLINE_FALLBACK, "Offline QR ready (Wi-Fi discovery $errorCode)")
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            discoveryListener = discListener
            nsdMgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
        }.onFailure {
            running.set(false)
            onState(P2pSyncState.OFFLINE_FALLBACK, "Offline QR ready")
        }
    }

    private fun resolvePeer(
        nsdMgr: NsdManager,
        service: NsdServiceInfo,
        localPairId: String,
        onState: (P2pSyncState, String) -> Unit,
        onStatusUpdated: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    // A link-local IPv6 address may come without the interface it belongs to.
                    val host = info.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: info.hostAddresses.firstOrNull() ?: return
                    val peerPair = info.attributes["pairId"]?.let { String(it, Charsets.UTF_8) }
                    if (peerPair == null || peerPair == localPairId) {
                        if (!activeInfoCallbacks.remove(this)) return // Android reports each change of the service.
                        runCatching { nsdMgr.unregisterServiceInfoCallback(this) }
                        connectAndSync(host, info.port, localPairId, onState, onStatusUpdated)
                    }
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            activeInfoCallbacks.add(cb)
            runCatching { nsdMgr.registerServiceInfoCallback(service, NSD_CALLBACKS, cb) }
        } else {
            synchronized(resolveQueue) {
                resolveQueue.addLast(service)
                if (!isResolving) {
                    drainResolveQueue(nsdMgr, localPairId, onState, onStatusUpdated)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue(
        nsdMgr: NsdManager,
        localPairId: String,
        onState: (P2pSyncState, String) -> Unit,
        onStatusUpdated: (String) -> Unit
    ) {
        val next = synchronized(resolveQueue) {
            if (resolveQueue.isEmpty()) {
                isResolving = false
                return
            }
            isResolving = true
            resolveQueue.removeFirst()
        }
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                drainResolveQueue(nsdMgr, localPairId, onState, onStatusUpdated)
            }
        }
        resolveTimeoutHandler.postDelayed(timeoutRunnable, 4_000L)
        nsdMgr.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                resolveTimeoutHandler.removeCallbacks(timeoutRunnable)
                if (completed.compareAndSet(false, true)) {
                    drainResolveQueue(nsdMgr, localPairId, onState, onStatusUpdated)
                }
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                resolveTimeoutHandler.removeCallbacks(timeoutRunnable)
                if (!completed.compareAndSet(false, true)) return
                val host = info.host
                val peerPair = info.attributes["pairId"]?.let { String(it, Charsets.UTF_8) }
                if (host != null && (peerPair == null || peerPair == localPairId)) {
                    connectAndSync(host, info.port, localPairId, onState, onStatusUpdated)
                }
                drainResolveQueue(nsdMgr, localPairId, onState, onStatusUpdated)
            }
        })
    }

    private fun connectAndSync(
        host: InetAddress,
        port: Int,
        pairId: String,
        onState: (P2pSyncState, String) -> Unit,
        onStatusUpdated: (String) -> Unit
    ) {
        runInSession {
            runCatching {
                val expectedFp = ParentCommandEngine.getPeerCertFingerprint(context)
                val sslCtx = if (!expectedFp.isNullOrBlank()) {
                    createPinnedTls13Context(expectedFp)
                } else {
                    // Fallback when paired via legacy 5-field QR: TLS 1.3 transport + strict HMAC token verification
                    createTransportTls13Context()
                }
                val socket = (sslCtx.socketFactory.createSocket() as SSLSocket).apply {
                    connect(java.net.InetSocketAddress(host, port), 4_000)
                    soTimeout = 4_000
                    startHandshake()
                }
                val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return@runCatching
                val secretBytes = TotpEngine.decodeBase32(b32)
                if (secretBytes.isEmpty()) return@runCatching
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                onState(P2pSyncState.CONNECTED_ENCRYPTED, "Connected & encrypted")
                socket.use { sock ->
                    val outbound = runBlocking { FamilyOutbox.nextFrame(context, nowUtc) }
                    val frame = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                    val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8))
                    writer.write(frame)
                    writer.write("\n")
                    writer.flush()

                    val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
                    val replyRaw = readBoundedFrame(reader)
                    if (replyRaw != null) {
                        val replyNowUtc = TrustedTimeClock.now().trustedUtcMs
                        P2pSyncProtocol.decodeAuthenticated(replyRaw, secretBytes, replyNowUtc)?.let { env ->
                            if (env.pairId == pairId) {
                                runBlocking { FamilyOutbox.onReply(context, outbound, env.tokens) }
                                processIncomingTokens(env.tokens, onStatusUpdated)
                            }
                        }
                    }
                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                    val agr = FamilyTrustAndPairing.loadAgreement(context)
                    FamilyTrustAndPairing.saveAgreement(context, agr.copy(lastSyncedUtc = nowUtc))
                    onState(P2pSyncState.SYNCED, "Synced just now")
                }
            }.onFailure { error ->
                val otherKey = generateSequence(error) { it.cause }.any { it is PinMismatchException }
                onState(
                    P2pSyncState.OFFLINE_FALLBACK,
                    if (otherKey) "The other phone has a new sync key. Pair again to sync over Wi-Fi." else "Offline QR ready"
                )
            }
        }
    }

    /** Android may still report a phone while the session ends. Then there is nothing left to run it on. */
    private fun runInSession(work: () -> Unit) {
        try {
            executor.execute(work)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun handleIncomingPeer(
        socket: SSLSocket,
        pairId: String,
        onState: (P2pSyncState, String) -> Unit,
        onStatusUpdated: (String) -> Unit
    ) {
        runCatching {
            socket.soTimeout = 4_000
            socket.startHandshake()
            onState(P2pSyncState.CONNECTED_ENCRYPTED, "Connected & encrypted")
            socket.use { sock ->
                val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return@runCatching
                val secretBytes = TotpEngine.decodeBase32(b32)
                if (secretBytes.isEmpty()) return@runCatching
                val nowUtc = TrustedTimeClock.now().trustedUtcMs
                val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
                val incomingRaw = readBoundedFrame(reader) ?: return@runCatching
                val env = P2pSyncProtocol.decodeAuthenticated(incomingRaw, secretBytes, nowUtc)
                if (env == null || env.pairId != pairId) {
                    return@runCatching
                }
                processIncomingTokens(env.tokens, onStatusUpdated)
                // Includes a receipt for every token just handled. Ours stay queued until the peer sends receipts too.
                val outbound = runBlocking { FamilyOutbox.nextFrame(context, nowUtc) }
                val reply = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8))
                writer.write(reply)
                writer.write("\n")
                writer.flush()

                val agr = FamilyTrustAndPairing.loadAgreement(context)
                FamilyTrustAndPairing.saveAgreement(context, agr.copy(lastSyncedUtc = nowUtc))
                onState(P2pSyncState.SYNCED, "Synced just now")
            }
        }
    }

    private fun readBoundedFrame(reader: BufferedReader): String? {
        val sb = StringBuilder()
        while (sb.length < P2pSyncProtocol.MAX_FRAME_BYTES) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            sb.append(line).append('\n')
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun enqueueLocalStatusAndApps(pairId: String) {
        runCatching {
            val sender = ChildPhone.senderId(pairId, ParentCommandEngine.getDeviceTag(context))
            val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return
            val secretBytes = TotpEngine.decodeBase32(b32)
            if (secretBytes.isEmpty()) return
            val nowUtc = TrustedTimeClock.now().trustedUtcMs
            val dao = AppDatabase.getInstance(context).lockDao()
            runBlocking {
                val rule = dao.getRule(GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID) ?: return@runBlocking
                val cycleKey = LockPolicyEngine.computeCycleKey(nowUtc, rule.zoneId, rule.resetHour)
                val usedMin = ((dao.getPoolUsage(rule.ruleId, cycleKey)?.usedMs ?: 0L) / 60_000L).toInt()
                val budgetMin = (rule.dailyBudgetMs / 60_000L).toInt()
                val locked = usedMin >= budgetMin && rule.enabled
                val statTok = ParentCommandEngine.signChildStatus(secretBytes, sender, usedMin, budgetMin, locked, nowUtc).toTokenString()
                FamilyOutbox.enqueue(context, statTok, nowUtc)

                val pm = context.packageManager
                val labels = dao.getMembersForRule(rule.ruleId).map { m ->
                    runCatching { pm.getApplicationLabel(pm.getApplicationInfo(m.packageName, 0)).toString() }
                        .getOrDefault(m.packageName)
                }
                val appsTok = ParentCommandEngine.signRestrictedApps(secretBytes, sender, labels, nowUtc).toTokenString()
                FamilyOutbox.enqueue(context, appsTok, nowUtc)
            }
        }
    }

    private fun processIncomingTokens(tokens: List<String>, onStatusUpdated: (String) -> Unit) = runBlocking {
        for (token in tokens) FamilyInbox.receive(context, token)?.let(onStatusUpdated)
    }

    fun stopDiscovery() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { discoveryListener?.let { nsd?.stopServiceDiscovery(it) } }
        discoveryListener = null
        runCatching { registrationListener?.let { nsd?.unregisterService(it) } }
        registrationListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activeInfoCallbacks.forEach { cb ->
                runCatching { nsd?.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback) }
            }
            activeInfoCallbacks.clear()
        }
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        runCatching { executor.shutdownNow() }
    }

    companion object {
        const val SERVICE_TYPE = "_omnimonitor._tcp."
        private const val OLD_TLS_KEY_ALIAS = "omni_p2p_tls_ec"

        /** The first key only allowed SHA-256, but the TLS library hashes by itself and asks for a plain signature. */
        private const val TLS_KEY_ALIAS = "omni_p2p_tls_ec_v2"

        /**
         * NsdManager reports the end of a callback on this executor after the session is over. An executor that is shut
         * down by then throws on Android's own thread, which ends the whole app.
         */
        internal val NSD_CALLBACKS: java.util.concurrent.Executor = Executors.newSingleThreadExecutor { work ->
            Thread(work, "omni-nsd").apply { isDaemon = true }
        }

        private const val FLUSH_MS = 12_000L
        private val flushRequested = AtomicBoolean(false)
        private val flushing = kotlinx.coroutines.sync.Mutex()

        @androidx.annotation.VisibleForTesting
        internal var flushSession: suspend (Context) -> Unit = { app ->
            val wifi = WifiP2pSyncManager(app)
            val ble = BleP2pSyncManager(app)
            runCatching { ble.startSyncSession(lowLatency = true) }
            try {
                wifi.startSyncSession(onState = { _, _ -> })
                kotlinx.coroutines.delay(FLUSH_MS)
            } finally {
                wifi.stopDiscovery()
            }
            // A second Bluetooth session would cut off a long message. SyncDeadline ends this one in any case.
            kotlinx.coroutines.withTimeoutOrNull(SyncDeadline.LONGEST_MS) { while (ble.isRunning) kotlinx.coroutines.delay(500L) }
        }

        /** Syncs over Wi-Fi and Bluetooth now. A request during a sync leads to one more round, not to a second sync beside it. */
        suspend fun flushNow(context: Context) {
            flushRequested.set(true)
            if (!flushing.tryLock()) return
            try {
                while (flushRequested.getAndSet(false)) runCatching { flushSession(context.applicationContext) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            } finally {
                flushing.unlock()
            }
        }

        /** Asks the monitor service to call [flushNow], because it may run in the background. */
        fun triggerImmediateFlush(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                val svc = android.content.Intent(appCtx, com.omniguard.app.GuardMonitorService::class.java).apply {
                    action = com.omniguard.app.GuardMonitorService.ACTION_FLUSH_P2P
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(svc)
                } else {
                    appCtx.startService(svc)
                }
            }.onFailure {
                CoroutineScope(Dispatchers.IO).launch { flushNow(appCtx) }
            }
        }

        fun computeCertSha256Hex(certEncoded: ByteArray): String {
            return MessageDigest.getInstance("SHA-256")
                .digest(certEncoded)
                .joinToString("") { "%02x".format(it) }
        }

        fun getOrCreateLocalCertFingerprintSha256Hex(): String? = runCatching {
            val ks = getOrCreateTlsKeyStore() ?: return null
            val cert = ks.getCertificate(TLS_KEY_ALIAS) ?: return null
            computeCertSha256Hex(cert.encoded)
        }.getOrNull()

        private fun getOrCreateTlsKeyStore(): KeyStore? = runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(TLS_KEY_ALIAS)) {
                val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                gen.initialize(
                    KeyGenParameterSpec.Builder(
                        TLS_KEY_ALIAS,
                        KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                    )
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                        .setCertificateSubject(X500Principal("CN=OmniMonitorP2P"))
                        .build()
                )
                gen.generateKeyPair()
                runCatching { ks.deleteEntry(OLD_TLS_KEY_ALIAS) }
            }
            ks
        }.getOrNull()

        private fun createServerTls13Context(): SSLContext? = runCatching {
            val ks = getOrCreateTlsKeyStore() ?: return null
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(ks, null)
            }
            (runCatching { SSLContext.getInstance("TLSv1.3") }.getOrElse { SSLContext.getInstance("TLS") }).apply {
                init(kmf.keyManagers, null, null)
            }
        }.getOrNull()

        private fun createTransportTls13Context(): SSLContext {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(null, arrayOf<TrustManager>(tm), null)
            }
        }

        fun createPinnedTls13Context(expectedSha256Hex: String): SSLContext {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw java.security.cert.CertificateException("Empty certificate chain")
                    val fp = computeCertSha256Hex(leaf.encoded)
                    if (!MessageDigest.isEqual(fp.toByteArray(), expectedSha256Hex.lowercase().toByteArray())) {
                        throw PinMismatchException()
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            return SSLContext.getInstance("TLSv1.3").apply {
                init(null, arrayOf<TrustManager>(tm), null)
            }
        }
    }
}
