package com.omnimonitor.app.telemetry.firewall

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DnsSinkholeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = DatagramSocket(0, InetAddress.getLoopbackAddress())
    private val asked = AtomicInteger()

    @After
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun query(id: Int, name: String): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf((id shr 8).toByte(), id.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        name.split('.').forEach { write(it.length); write(it.toByteArray()) }
        write(byteArrayOf(0, 0, 1, 0, 1))
    }.toByteArray()

    /** Answers every name except those that start with "dead", like a server that drops some questions. */
    private fun startServer(ttlSeconds: Int = 30) = thread(isDaemon = true) {
        runCatching {
            while (true) {
                val packet = DatagramPacket(ByteArray(1500), 1500)
                server.receive(packet)
                asked.incrementAndGet()
                val q = packet.data.copyOf(packet.length)
                if (String(q, 13, 4) == "dead") continue
                q[2] = (q[2].toInt() or 0x80).toByte()
                q[7] = 1
                val record = ByteBuffer.allocate(16).putShort(0xC00C.toShort()).putShort(1).putShort(1)
                    .putInt(ttlSeconds).putShort(4).put(byteArrayOf(1, 2, 3, 4)).array()
                val answer = q + record
                server.send(DatagramPacket(answer, answer.size, packet.address, packet.port))
            }
        }
    }

    private fun forwarder(now: () -> Long = { System.nanoTime() / 1_000_000 }) = DnsForwarder(
        scope, { listOf(InetAddress.getLoopbackAddress()) }, {}, {}, port = server.localPort, now = now
    )

    @Test
    fun oneDeadLookup_doesNotHoldUpTheOthers() {
        startServer()
        val forwarder = forwarder()
        val done = CountDownLatch(10)
        val ids = ConcurrentLinkedQueue<Int>()
        val start = System.nanoTime()
        forwarder.forward(query(1, "dead.example.com")) { }
        for (i in 10 until 20) forwarder.forward(query(i, "host$i.example.com")) { ids += it[1].toInt(); done.countDown() }
        assertTrue(done.await(1, TimeUnit.SECONDS))
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $tookMs ms, a serial forwarder needs more than 1500", tookMs < 1_000)
        assertEquals((10 until 20).toSet(), ids.toSet())
    }

    @Test
    fun aRepeatedQuestion_isAnsweredFromTheCache_untilItExpires() {
        startServer(ttlSeconds = 30)
        var clock = 0L
        val forwarder = forwarder { clock }
        fun ask(id: Int): ByteArray {
            val latch = CountDownLatch(1)
            var answer = ByteArray(0)
            forwarder.forward(query(id, "Example.com")) { answer = it; latch.countDown() }
            assertTrue(latch.await(2, TimeUnit.SECONDS))
            return answer
        }
        ask(1)
        clock = 29_000
        assertEquals("the answer must carry the new question's id", 2, ask(2)[1].toInt())
        assertEquals(1, asked.get())
        clock = 31_000
        ask(3)
        assertEquals(2, asked.get())
    }

    @Test
    fun aBlockListWithOnlyUninstalledApps_neverBecomesATunnelForTheWholePhone() {
        val config = FirewallConfig(enabled = true, blockedPackages = setOf("gone.app"))
        assertEquals(TunnelPlan.Off, TunnelPlan.of(config, "me") { false })
        assertEquals(TunnelPlan.DnsOnly, TunnelPlan.of(config.copy(dnsSinkholeMode = true), "me") { false })
        val mixed = config.copy(blockedPackages = setOf("gone.app", "here.app", "me"))
        assertEquals(TunnelPlan.BlockApps(setOf("here.app")), TunnelPlan.of(mixed, "me") { it != "gone.app" })
    }

    @Test
    fun theConfiguration_survivesTheEndOfTheProcess() {
        LocalFirewallVpnService.forgetLoadedConfigForTest()
        LocalFirewallVpnService.setDnsSinkholeMode(context, true)
        LocalFirewallVpnService.toggleBlockedPackage(context, "com.example.app")
        LocalFirewallVpnService.updateConfig(context) { it.copy(enabled = true, gamingDomainPackEnabled = true, blockTrackers = false) }
        LocalFirewallVpnService.forgetLoadedConfigForTest()
        assertFalse(LocalFirewallVpnService.state.value.dnsSinkholeMode)
        assertEquals(
            FirewallConfig(true, setOf("com.example.app"), true, true, false), LocalFirewallVpnService.config(context)
        )
        assertTrue(LocalFirewallVpnService.state.value.gamingDomainPackEnabled)
    }

    private fun udp6(dns: ByteArray): ByteArray = ByteArray(48 + dns.size).also { p ->
        p[0] = 0x60
        ByteBuffer.wrap(p, 4, 2).putShort((8 + dns.size).toShort())
        p[6] = 17
        p[8] = 0xfd.toByte(); p[23] = 2; p[24] = 0xfd.toByte(); p[39] = 1
        ByteBuffer.wrap(p, 40, 8).putShort(40000.toShort()).putShort(53).putShort((8 + dns.size).toShort())
        dns.copyInto(p, 48)
    }

    /** Written apart from the code under test: adds up the pseudo-header and the UDP part, checksum included. */
    private fun sumIsValid(p: ByteArray): Boolean {
        val udpLength = p.size - 40
        val pseudo = p.copyOfRange(8, 40) + ByteBuffer.allocate(8).putInt(udpLength).putInt(17).array()
        val all = pseudo + p.copyOfRange(40, p.size) + if (udpLength % 2 == 1) byteArrayOf(0) else byteArrayOf()
        var sum = 0
        val words = ByteBuffer.wrap(all)
        while (words.hasRemaining()) {
            sum += words.short.toInt() and 0xFFFF
            if (sum > 0xFFFF) sum -= 0xFFFF
        }
        return sum == 0xFFFF && (p[46].toInt() or p[47].toInt()) != 0
    }

    @Test
    fun ipv6Answers_carryAValidChecksum() {
        for (name in listOf("poki.com", "crazygames.com")) {
            val dns = query(7, name)
            val request = udp6(dns)
            assertTrue(sumIsValid(DnsPackets.nxdomain(request, request.size)!!))
            assertTrue(sumIsValid(DnsPackets.answer(request, dns)))
            assertArrayEquals(dns, DnsPackets.dnsPayload(request, request.size))
            val log = DnsPackets.parse(request, request.size) { it == name }!!
            assertTrue(log.isGamingDomainMatch)
        }
    }

    @Test
    fun browsersEncryptedDns_isRecognised() {
        assertTrue(DnsBlocklist.isEncryptedDnsHost("mozilla.cloudflare-dns.com"))
        assertTrue(DnsBlocklist.isEncryptedDnsHost("DNS.google"))
        assertFalse(DnsBlocklist.isEncryptedDnsHost("google.com"))
    }
}
