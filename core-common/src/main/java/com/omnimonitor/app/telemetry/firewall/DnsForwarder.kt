package com.omnimonitor.app.telemetry.firewall

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch

/**
 * Passes DNS questions to the network's own servers, many at a time, so that one slow or dead server never holds
 * up the other lookups. Answers are kept for as long as they say, up to a minute.
 */
internal class DnsForwarder(
    private val scope: CoroutineScope,
    /** The servers to ask, best first. Read for every question, because the network can change at any time. */
    private val servers: () -> List<InetAddress>,
    /** Keeps a socket out of the tunnel, or its question would come straight back. */
    private val prepareUdp: (DatagramSocket) -> Unit,
    private val prepareTcp: (Socket) -> Unit,
    private val port: Int = 53,
    private val timeoutMs: Int = 1_500,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private class Cached(val answer: ByteArray, val storedAt: Long, val expiresAt: Long)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val workers = Dispatchers.IO.limitedParallelism(PARALLEL)
    private val waiting = AtomicInteger()
    private val cache = object : LinkedHashMap<String, Cached>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Cached>) = size > CACHE_SIZE
    }

    /** Calls [onAnswer] from another thread when an answer arrives. Without one the asking app retries by itself. */
    fun forward(query: ByteArray, onAnswer: (ByteArray) -> Unit) {
        val key = DnsMessage.questionKey(query) ?: return
        lookUp(key, query)?.let { return onAnswer(it) }
        if (waiting.incrementAndGet() > MAX_WAITING) {
            waiting.decrementAndGet()
            return
        }
        scope.launch(workers) {
            try {
                for (server in servers().distinct()) {
                    val answer = runCatching { ask(server, query) }.getOrNull() ?: continue
                    remember(key, answer)
                    onAnswer(answer)
                    break
                }
            } finally {
                waiting.decrementAndGet()
            }
        }
    }

    private fun ask(server: InetAddress, query: ByteArray): ByteArray? = DatagramSocket().use { socket ->
        prepareUdp(socket)
        socket.soTimeout = timeoutMs
        // Connecting makes the socket ignore packets from anyone else.
        socket.connect(server, port)
        socket.send(DatagramPacket(query, query.size))
        val buffer = ByteArray(4096)
        val packet = DatagramPacket(buffer, buffer.size)
        socket.receive(packet)
        val answer = buffer.copyOf(packet.length)
        if (!DnsMessage.answers(query, answer)) return null
        if (!DnsMessage.isTruncated(answer)) return answer
        // The tunnel only carries UDP, so fetch the full answer here instead of letting the app try TCP.
        runCatching { askOverTcp(server, query) }.getOrNull()?.takeIf { it.size <= MAX_TUNNEL_ANSWER } ?: answer
    }

    private fun askOverTcp(server: InetAddress, query: ByteArray): ByteArray = Socket().use { socket ->
        prepareTcp(socket)
        socket.soTimeout = timeoutMs
        socket.connect(InetSocketAddress(server, port), timeoutMs)
        DataOutputStream(socket.getOutputStream().buffered()).apply {
            writeShort(query.size)
            write(query)
            flush()
        }
        val input = DataInputStream(socket.getInputStream())
        ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
    }

    private fun lookUp(key: String, query: ByteArray): ByteArray? = synchronized(cache) {
        val hit = cache[key] ?: return null
        if (now() >= hit.expiresAt) {
            cache.remove(key)
            return null
        }
        hit.answer.copyOf().also {
            it[0] = query[0]
            it[1] = query[1]
        }
    }

    private fun remember(key: String, answer: ByteArray) {
        val seconds = DnsMessage.cacheSeconds(answer).coerceAtMost(MAX_CACHE_SECONDS)
        if (seconds > 0) synchronized(cache) { cache[key] = Cached(answer, now(), now() + seconds * 1_000L) }
    }

    fun clearCache() = synchronized(cache) { cache.clear() }

    private companion object {
        const val PARALLEL = 32
        const val MAX_WAITING = 256
        const val CACHE_SIZE = 500
        const val MAX_CACHE_SECONDS = 60L
        const val MAX_TUNNEL_ANSWER = 1_400
    }
}

/** Just enough of the DNS format to match, cache and check messages. */
internal object DnsMessage {
    private fun u16(m: ByteArray, at: Int) = ((m[at].toInt() and 0xFF) shl 8) or (m[at + 1].toInt() and 0xFF)

    private fun skipName(m: ByteArray, from: Int): Int {
        var at = from
        while (true) {
            val length = m[at].toInt() and 0xFF
            if (length == 0) return at + 1
            if (length and 0xC0 == 0xC0) return at + 2
            at += 1 + length
        }
    }

    /** The question, without the message id. Two queries with the same key have the same answer. */
    fun questionKey(m: ByteArray): String? = runCatching {
        if (m.size < 12 || u16(m, 4) != 1) return null
        val end = skipName(m, 12) + 4
        String(m, 12, end - 12, Charsets.ISO_8859_1).lowercase() + "|" + (m[2].toInt() and 1) + (m[3].toInt() and 0x30)
    }.getOrNull()

    fun answers(query: ByteArray, answer: ByteArray): Boolean = answer.size >= 12 &&
        answer[0] == query[0] && answer[1] == query[1] && answer[2].toInt() and 0x80 != 0

    fun isTruncated(m: ByteArray): Boolean = m[2].toInt() and 0x02 != 0

    /** The shortest lifetime among the answers. 0 for errors, empty and truncated answers. */
    fun cacheSeconds(m: ByteArray): Long = runCatching {
        val count = u16(m, 6)
        if (isTruncated(m) || m[3].toInt() and 0x0F != 0 || count == 0) return 0L
        var at = skipName(m, 12) + 4
        var shortest = Long.MAX_VALUE
        repeat(count) {
            at = skipName(m, at)
            shortest = minOf(shortest, (u16(m, at + 4).toLong() shl 16) or u16(m, at + 6).toLong())
            at += 10 + u16(m, at + 8)
        }
        shortest
    }.getOrDefault(0L)
}
