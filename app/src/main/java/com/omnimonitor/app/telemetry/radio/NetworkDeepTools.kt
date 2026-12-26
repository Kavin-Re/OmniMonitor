package com.omnimonitor.app.telemetry.radio

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.os.CancellationSignal
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume

data class RawDnsResult(
    val domain: String,
    val latencyMs: Long,
    val answerSummary: String
)

data class TlsCertReport(
    val host: String,
    val protocol: String,
    val cipherSuite: String,
    val subject: String,
    val issuer: String,
    val validUntil: String,
    val sha256Fingerprint: String
)

data class LinkAndInterfaceSnapshot(
    val interfaceName: String = "None",
    val privateDnsServer: String = "Disabled / Auto",
    val dnsServers: List<String> = emptyList(),
    val localInterfaces: List<String> = emptyList()
)

object NetworkDeepTools {
    private val dnsExecutor = Executors.newFixedThreadPool(2)

    fun inspectLinkAndInterfaces(context: Context): LinkAndInterfaceSnapshot {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val lp = cm?.getLinkProperties(cm.activeNetwork)
        val dns = lp?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
        val privDns = lp?.privateDnsServerName ?: if (lp?.isPrivateDnsActive == true) "Active (Opportunistic)" else "Off"

        val ifaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { it.isUp && !it.isLoopback }
                ?.map { iface ->
                    val addrs = iface.inetAddresses.toList().mapNotNull { it.hostAddress }.take(2).joinToString(", ")
                    "${iface.name}: ${addrs.ifBlank { "no IP" }}"
                } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        return LinkAndInterfaceSnapshot(
            interfaceName = lp?.interfaceName ?: "None",
            privateDnsServer = privDns,
            dnsServers = dns,
            localInterfaces = ifaces
        )
    }

    suspend fun queryRawDns(domain: String): RawDnsResult = withContext(Dispatchers.IO) {
        val cleanDomain = domain.trim().ifBlank { "example.com" }
        val start = SystemClock.elapsedRealtime()
        withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    val queryPacket = buildDnsAQuery(cleanDomain)
                    DnsResolver.getInstance().rawQuery(
                        null,
                        queryPacket,
                        DnsResolver.FLAG_EMPTY,
                        dnsExecutor,
                        signal,
                        object : DnsResolver.Callback<ByteArray> {
                            override fun onAnswer(answer: ByteArray, rcode: Int) {
                                val ms = SystemClock.elapsedRealtime() - start
                                if (cont.isActive) {
                                    cont.resume(
                                        RawDnsResult(
                                            domain = cleanDomain,
                                            latencyMs = ms,
                                            answerSummary = "rcode=$rcode • ${answer.size} bytes raw DNS response"
                                        )
                                    )
                                }
                            }

                            override fun onError(error: DnsResolver.DnsException) {
                                val ms = SystemClock.elapsedRealtime() - start
                                if (cont.isActive) {
                                    cont.resume(RawDnsResult(cleanDomain, ms, "Error: ${error.message}"))
                                }
                            }
                        }
                    )
                } catch (e: Exception) {
                    val ms = SystemClock.elapsedRealtime() - start
                    if (cont.isActive) cont.resume(RawDnsResult(cleanDomain, ms, "Failed: ${e.message}"))
                }
            }
        } ?: RawDnsResult(cleanDomain, SystemClock.elapsedRealtime() - start, "Timed out after 5000ms")
    }

    suspend fun inspectTlsCertificate(host: String, port: Int = 443): TlsCertReport = withContext(Dispatchers.IO) {
        val cleanHost = host.trim().ifBlank { "example.com" }
        try {
            val addrs = InetAddress.getAllByName(cleanHost)
            val targetAddr = addrs.firstOrNull() ?: throw IllegalArgumentException("Unresolvable host")
            if (addrs.any { com.omnimonitor.app.telemetry.network.NetworkDeepToolsC1.isSsrfBlockedAddress(it) }) {
                throw SecurityException("Blocked private/loopback/link-local target address")
            }
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(targetAddr, port) as SSLSocket).use { socket ->
                socket.soTimeout = 4000
                val params = socket.sslParameters
                if (!cleanHost.all { it.isDigit() || it == '.' || it == ':' }) {
                    params.serverNames = listOf(SNIHostName(cleanHost))
                }
                socket.sslParameters = params
                socket.startHandshake()
                val session = socket.session
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(cleanHost, session)) {
                    throw SecurityException("TLS hostname verification failed for $cleanHost")
                }
                val cert = session.peerCertificates.firstOrNull() as? X509Certificate
                val sha256 = cert?.encoded?.let { bytes ->
                    MessageDigest.getInstance("SHA-256").digest(bytes)
                        .joinToString(":") { "%02X".format(it) }
                } ?: "N/A"
                TlsCertReport(
                    host = cleanHost,
                    protocol = session.protocol,
                    cipherSuite = session.cipherSuite,
                    subject = cert?.subjectX500Principal?.name ?: "Unknown",
                    issuer = cert?.issuerX500Principal?.name ?: "Unknown",
                    validUntil = cert?.notAfter?.toString() ?: "Unknown",
                    sha256Fingerprint = sha256
                )
            }
        } catch (e: Exception) {
            TlsCertReport(cleanHost, "Error", "—", e.message ?: e.javaClass.simpleName, "—", "—", "—")
        }
    }

    fun buildDnsAQuery(domain: String): ByteArray {
        val labels = domain.split('.').filter { it.isNotEmpty() }
        val qnameLen = labels.sumOf { 1 + it.length } + 1
        val buf = ByteBuffer.allocate(12 + qnameLen + 4)
        buf.putShort(0x1234.toShort()) // Transaction ID
        buf.putShort(0x0100.toShort()) // Standard query, RD=1
        buf.putShort(1) // QDCOUNT
        buf.putShort(0) // ANCOUNT
        buf.putShort(0) // NSCOUNT
        buf.putShort(0) // ARCOUNT
        labels.forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            buf.put(bytes.size.toByte())
            buf.put(bytes)
        }
        buf.put(0) // Root terminator
        buf.putShort(1) // QTYPE = A
        buf.putShort(1) // QCLASS = IN
        return buf.array()
    }
}
