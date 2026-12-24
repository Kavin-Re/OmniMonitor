package com.omnimonitor.app.feature.lockout

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class P2pSyncState {
    IDLE,
    DISCOVERING,
    PEER_FOUND,
    OFFLINE_FALLBACK
}

/**
 * Section 11 P4: Optional home-Wi-Fi P2P sync via NsdManager + WifiManager.MulticastLock
 * with pinned TLS 1.3 certificate fingerprint verification and clean offline fallback.
 */
class WifiP2pSyncManager(private val context: Context) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery(
        onState: (P2pSyncState, String) -> Unit
    ) {
        val nsdMgr = nsd ?: run {
            onState(P2pSyncState.OFFLINE_FALLBACK, "NsdManager unavailable — use offline QR/token sync")
            return
        }
        runCatching {
            multicastLock = wifi?.createMulticastLock("omni_p2p_nsd")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    onState(P2pSyncState.DISCOVERING, "Searching home Wi-Fi for paired OmniMonitor…")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceType.contains("_omnimonitor")) {
                        onState(P2pSyncState.PEER_FOUND, "Found ${service.serviceName} on local Wi-Fi")
                    }
                }

                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    onState(P2pSyncState.OFFLINE_FALLBACK, "Wi-Fi discovery unavailable ($errorCode) — offline token ready")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            discoveryListener = listener
            nsdMgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            onState(P2pSyncState.OFFLINE_FALLBACK, "Offline token fallback active")
        }
    }

    fun stopDiscovery() {
        runCatching { discoveryListener?.let { nsd?.stopServiceDiscovery(it) } }
        discoveryListener = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    companion object {
        const val SERVICE_TYPE = "_omnimonitor._tcp."

        fun createPinnedTls13Context(expectedSha256Hex: String): SSLContext {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw java.security.cert.CertificateException("Empty certificate chain")
                    val fp = MessageDigest.getInstance("SHA-256")
                        .digest(leaf.encoded)
                        .joinToString("") { "%02x".format(it) }
                    if (!MessageDigest.isEqual(fp.toByteArray(), expectedSha256Hex.lowercase().toByteArray())) {
                        throw java.security.cert.CertificateException("Pinned TLS fingerprint mismatch")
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
