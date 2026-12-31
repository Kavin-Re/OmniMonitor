package com.omnimonitor.app.feature.lockout

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.notifications.OmniNotificationRouter
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Cuts OMNI_FRAME_V2 payloads into BLE GATT packets.
 *
 * Up to 64 chunks: [seq, total, payload...], which every version understands.
 * More chunks: [seq low, 0, seq high (4 bits) + total high (4 bits), total low, payload...], and the frame is gzipped
 * when that helps. Older versions drop these packets because of the 0. They never got such a frame before either.
 */
object BleChunkCodec {
    const val MAX_CHUNKS = 64
    const val MAX_LONG_CHUNKS = 4_095
    const val DEFAULT_CHUNK_PAYLOAD = 180

    /** What fits into one write on the smallest MTU of 23: 3 bytes belong to Bluetooth and 2 to the short header. */
    const val SMALLEST_CHUNK_PAYLOAD = 18

    fun encodeChunks(frameBytes: ByteArray, chunkPayloadSize: Int = DEFAULT_CHUNK_PAYLOAD): List<ByteArray> {
        if (frameBytes.isEmpty() || frameBytes.size > P2pSyncProtocol.MAX_FRAME_BYTES) return emptyList()
        val packetSize = 2 + chunkPayloadSize.coerceIn(16, 480)
        val short = split(frameBytes, packetSize - 2)
        if (short.size <= MAX_CHUNKS) {
            return short.mapIndexed { i, part -> byteArrayOf(i.toByte(), short.size.toByte()) + part }
        }
        val zipped = gzip(frameBytes)
        val long = split(if (zipped.size < frameBytes.size) zipped else frameBytes, packetSize - 4)
        if (long.size > MAX_LONG_CHUNKS) return emptyList()
        return long.mapIndexed { i, part ->
            byteArrayOf(i.toByte(), 0, ((i shr 8 shl 4) or (long.size shr 8)).toByte(), long.size.toByte()) + part
        }
    }

    private fun split(bytes: ByteArray, size: Int): List<ByteArray> =
        (bytes.indices step size).map { bytes.copyOfRange(it, minOf(it + size, bytes.size)) }

    private fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    /** Frames are text, so the two gzip marker bytes cannot begin one. Null when the content is broken or too long. */
    internal fun unzipIfNeeded(bytes: ByteArray): ByteArray? {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return runCatching {
            GZIPInputStream(bytes.inputStream()).use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4_096)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > P2pSyncProtocol.MAX_FRAME_BYTES) return null
                }
                out.toByteArray()
            }
        }.getOrNull()
    }

    internal class Header(val seq: Int, val total: Int, val size: Int)

    internal fun headerOf(packet: ByteArray): Header? {
        if (packet.size < 3) return null
        val low = packet[0].toInt() and 0xFF
        val shortTotal = packet[1].toInt() and 0xFF
        val header = if (shortTotal != 0) {
            Header(low, shortTotal, 2).takeIf { shortTotal <= MAX_CHUNKS }
        } else {
            if (packet.size < 5) return null
            val high = packet[2].toInt() and 0xFF
            Header((high shr 4 shl 8) or low, ((high and 0x0F) shl 8) or (packet[3].toInt() and 0xFF), 4)
        }
        return header?.takeIf { it.seq < it.total }
    }
}

/**
 * The chunks of one reply. A phone with a small MTU reads a chunk in several parts: the first at offset 0 and
 * the rest at rising offsets of the same chunk.
 */
class BleReplyReader(chunks: List<ByteArray>) {
    private val waiting = ArrayDeque(chunks)
    private var current = ByteArray(0)

    /** Null when [offset] lies outside the chunk. An empty answer at offset 0 means that everything was read. */
    @Synchronized
    fun read(offset: Int): ByteArray? {
        if (offset == 0) current = waiting.removeFirstOrNull() ?: ByteArray(0)
        return if (offset in 0..current.size) current.copyOfRange(offset, current.size) else null
    }
}

class BleChunkAssembler {
    private var expectedTotal = -1
    private var lastActivityMs = 0L
    private var receivedBytes = 0
    private val chunks = mutableMapOf<Int, ByteArray>()

    @Synchronized
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        lastActivityMs > 0L && (nowMs - lastActivityMs) > 30_000L

    @Synchronized
    fun reset() {
        expectedTotal = -1
        lastActivityMs = 0L
        receivedBytes = 0
        chunks.clear()
    }

    @Synchronized
    fun offer(packet: ByteArray): ByteArray? {
        if (packet.size < 3) return null
        val nowMs = System.currentTimeMillis()
        if (isExpired(nowMs)) {
            reset()
        }
        lastActivityMs = nowMs
        val header = BleChunkCodec.headerOf(packet)
        if (header == null || (expectedTotal != -1 && expectedTotal != header.total)) {
            reset()
            return null
        }
        expectedTotal = header.total
        val part = packet.copyOfRange(header.size, packet.size)
        receivedBytes += part.size - (chunks.put(header.seq, part)?.size ?: 0)
        if (receivedBytes > P2pSyncProtocol.MAX_FRAME_BYTES) {
            reset()
            return null
        }
        if (chunks.size < expectedTotal) return null
        val merged = ByteArrayOutputStream(receivedBytes)
        for (i in 0 until expectedTotal) merged.write(chunks.getValue(i))
        reset()
        return BleChunkCodec.unzipIfNeeded(merged.toByteArray())
    }
}

/** When a session ends. Each packet moves the end back a little, up to [LONGEST_MS] after the start. */
internal class SyncDeadline(private val clock: () -> Long, private val schedule: (inMs: Long) -> Unit) {
    private var startedAt = 0L
    private var endsAt = 0L

    @Synchronized
    fun start(durationMs: Long) {
        startedAt = clock()
        endsAt = startedAt + durationMs
        schedule(durationMs)
    }

    @Synchronized
    fun stop() {
        endsAt = 0L
    }

    @Synchronized
    fun onProgress() {
        val now = clock()
        val wanted = minOf(now + QUIET_MS, startedAt + LONGEST_MS)
        if (endsAt == 0L || wanted <= endsAt) return
        endsAt = wanted
        schedule(wanted - now)
    }

    companion object {
        const val QUIET_MS = 5_000L
        const val LONGEST_MS = 60_000L
    }
}

/**
 * Zero-Pairing BLE GATT + Advertising sync (Bitchat-style offline transport).
 * Exchanges HMAC-SHA256 authenticated OMNI_FRAME_V2 packets over BLE without OS Bluetooth pairing.
 */
@SuppressLint("MissingPermission")
class BleP2pSyncManager(private val context: Context) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val running = AtomicBoolean(false)
    private var gattServer: BluetoothGattServer? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var activeGatt: BluetoothGatt? = null
    private val seenAddresses = mutableSetOf<String>()
    private val serverAssemblers = java.util.concurrent.ConcurrentHashMap<String, BleChunkAssembler>()
    private val clientAssembler = BleChunkAssembler()
    private val serverReplies = java.util.concurrent.ConcurrentHashMap<String, BleReplyReader>()
    private val stopRunnable = Runnable { stopSync() }
    private val deadline = SyncDeadline(android.os.SystemClock::elapsedRealtime) { inMs ->
        mainHandler.removeCallbacks(stopRunnable)
        mainHandler.postDelayed(stopRunnable, inMs)
    }

    /** True until the session ended. A long message keeps it open past its usual end. */
    val isRunning: Boolean get() = running.get()

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun startSyncSession(
        lowLatency: Boolean = false,
        onStatus: (String) -> Unit = {}
    ) {
        val bt = adapter
        if (bt == null || !bt.isEnabled || !hasBlePermissions()) return
        val b32 = ParentCommandEngine.getPairedSecretBase32(context) ?: return
        val secretBytes = TotpEngine.decodeBase32(b32)
        if (secretBytes.isEmpty()) return

        if (running.get()) stopSync()
        running.set(true)
        seenAddresses.clear()
        val pairId = ParentCommandEngine.getPairId(context)
        val pairTag = pairId.take(8).toByteArray(Charsets.UTF_8)

        // 1. Start GATT Server (no OS pairing required)
        runCatching {
            val rxChar = BluetoothGattCharacteristic(
                CHAR_RX_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val txChar = BluetoothGattCharacteristic(
                CHAR_TX_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(txChar)
                addCharacteristic(rxChar)
            }
            val server = btManager?.openGattServer(context, object : BluetoothGattServerCallback() {
                override fun onCharacteristicWriteRequest(
                    device: BluetoothDevice,
                    requestId: Int,
                    characteristic: BluetoothGattCharacteristic,
                    preparedWrite: Boolean,
                    responseNeeded: Boolean,
                    offset: Int,
                    value: ByteArray?
                ) {
                    if (characteristic.uuid == CHAR_TX_UUID && value != null) {
                        deadline.onProgress()
                        val nowMs = System.currentTimeMillis()
                        serverAssemblers.entries.removeIf { it.value.isExpired(nowMs) }
                        if (serverAssemblers.size >= 8 && !serverAssemblers.containsKey(device.address)) {
                            serverAssemblers.keys.firstOrNull()?.let { serverAssemblers.remove(it) }
                        }
                        val assembler = serverAssemblers.getOrPut(device.address) { BleChunkAssembler() }
                        val merged = assembler.offer(value)
                        if (merged != null) {
                            serverAssemblers.remove(device.address)
                            val nowUtc = TrustedTimeClock.now().trustedUtcMs
                            val env = P2pSyncProtocol.decodeAuthenticated(String(merged, Charsets.UTF_8), secretBytes, nowUtc)
                            if (env != null && env.pairId == pairId) {
                                processTokens(env.tokens, onStatus)
                                val outbound = runBlocking { FamilyOutbox.nextFrame(context, nowUtc) }
                                val reply = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                                val replyChunks = BleChunkCodec.encodeChunks(reply.toByteArray(Charsets.UTF_8))
                                serverReplies[device.address] = BleReplyReader(replyChunks)
                            }
                        }
                    }
                    if (responseNeeded) {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }
                }

                override fun onCharacteristicReadRequest(
                    device: BluetoothDevice,
                    requestId: Int,
                    offset: Int,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    if (characteristic.uuid == CHAR_RX_UUID) {
                        val reply = serverReplies[device.address]
                        if (reply != null) deadline.onProgress()
                        val part = if (reply != null) reply.read(offset) else ByteArray(0)
                        val status = if (part != null) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_INVALID_OFFSET
                        gattServer?.sendResponse(device, requestId, status, offset, part)
                    } else {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                }
            })
            server?.addService(service)
            gattServer = server
        }

        // 2. Start BLE Advertising (with pairId service data)
        val timeoutMs = if (lowLatency) 12_000 else 8_000
        runCatching {
            val advSettings = AdvertiseSettings.Builder()
                .setAdvertiseMode(if (lowLatency) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(true)
                .setTimeout(timeoutMs)
                .build()
            val advData = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
            val scanResponse = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceData(ParcelUuid(SERVICE_UUID), pairTag)
                .build()
            val cb = object : AdvertiseCallback() {
                override fun onStartFailure(errorCode: Int) {
                    onStatus("BLE advertise failed (code=$errorCode)")
                }
            }
            advertiseCallback = cb
            bt.bluetoothLeAdvertiser?.startAdvertising(advSettings, advData, scanResponse, cb)
        }

        // 3. Scan for paired peer advertising the same SERVICE_UUID + pairTag
        runCatching {
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(SERVICE_UUID))
                .build()
            val scanSettings = ScanSettings.Builder()
                .setScanMode(if (lowLatency) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED)
                .build()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val data = result.scanRecord?.getServiceData(ParcelUuid(SERVICE_UUID))
                    if (data != null && !data.contentEquals(pairTag)) return
                    val dev = result.device ?: return
                    if (!seenAddresses.add(dev.address)) return
                    connectAndExchange(dev, pairId, secretBytes, onStatus)
                }
            }
            scanCallback = cb
            bt.bluetoothLeScanner?.startScan(listOf(filter), scanSettings, cb)
        }

        deadline.start(timeoutMs.toLong())
    }

    private fun connectAndExchange(
        device: BluetoothDevice,
        pairId: String,
        secretBytes: ByteArray,
        onStatus: (String) -> Unit
    ) {
        runCatching {
            val gattCallback = object : BluetoothGattCallback() {
                private var chunks: List<ByteArray> = emptyList()
                private var chunkIdx = 0
                private var sentTokens: List<String> = emptyList()
                // Until the other phone agrees to more, only the smallest packets get through.
                private var negotiatedPayloadSize = BleChunkCodec.SMALLEST_CHUNK_PAYLOAD
                private var txCharRef: BluetoothGattCharacteristic? = null
                private var rxCharRef: BluetoothGattCharacteristic? = null

                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        runCatching { gatt.close() }
                        if (activeGatt == gatt) activeGatt = null
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        // No answer comes when Android does not accept the request.
                        if (!gatt.requestMtu(247)) gatt.discoverServices()
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        runCatching { gatt.close() }
                        if (activeGatt == gatt) activeGatt = null
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    negotiatedPayloadSize = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                        (mtu - 5).coerceIn(BleChunkCodec.SMALLEST_CHUNK_PAYLOAD, 480)
                    } else {
                        BleChunkCodec.SMALLEST_CHUNK_PAYLOAD
                    }
                    gatt.discoverServices()
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    val svc = gatt.getService(SERVICE_UUID) ?: run { gatt.disconnect(); return }
                    txCharRef = svc.getCharacteristic(CHAR_TX_UUID)
                    rxCharRef = svc.getCharacteristic(CHAR_RX_UUID)
                    val tx = txCharRef ?: run { gatt.disconnect(); return }

                    clientAssembler.reset()
                    val nowUtc = TrustedTimeClock.now().trustedUtcMs
                    val outbound = runBlocking { FamilyOutbox.nextFrame(context, nowUtc) }
                    sentTokens = outbound
                    val frame = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                    chunks = BleChunkCodec.encodeChunks(frame.toByteArray(Charsets.UTF_8), negotiatedPayloadSize)
                    chunkIdx = 0
                    // Many small packets take a while at the normal pace.
                    if (chunks.size > BleChunkCodec.MAX_CHUNKS) gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    if (chunks.isNotEmpty()) {
                        writeChunk(gatt, tx, chunks[0])
                    } else {
                        gatt.disconnect()
                    }
                }

                override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                    chunkIdx++
                    deadline.onProgress()
                    val tx = txCharRef
                    if (status == BluetoothGatt.GATT_SUCCESS && tx != null && chunkIdx < chunks.size) {
                        writeChunk(gatt, tx, chunks[chunkIdx])
                    } else {
                        rxCharRef?.let { gatt.readCharacteristic(it) } ?: gatt.disconnect()
                    }
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    handleCharacteristicRead(gatt, characteristic, value, status)
                }

                @Suppress("DEPRECATION")
                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        handleCharacteristicRead(gatt, characteristic, characteristic.value, status)
                    }
                }

                private fun writeChunk(gatt: BluetoothGatt, tx: BluetoothGattCharacteristic, payload: ByteArray) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeCharacteristic(tx, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    } else {
                        @Suppress("DEPRECATION")
                        tx.value = payload
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(tx)
                    }
                }

                private fun handleCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    raw: ByteArray?,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS && raw != null && raw.isNotEmpty()) {
                        deadline.onProgress()
                        val merged = clientAssembler.offer(raw)
                        if (merged == null) {
                            gatt.readCharacteristic(characteristic)
                            return
                        }
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        P2pSyncProtocol.decodeAuthenticated(String(merged, Charsets.UTF_8), secretBytes, nowUtc)?.let { env ->
                            if (env.pairId == pairId) {
                                runBlocking { FamilyOutbox.onReply(context, sentTokens, env.tokens) }
                                processTokens(env.tokens, onStatus)
                            }
                        }
                    }
                    gatt.disconnect()
                }
            }
            activeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, gattCallback)
            }
        }
    }

    private fun processTokens(tokens: List<String>, onStatus: (String) -> Unit) = runBlocking {
        for (token in tokens) FamilyInbox.receive(context, token)?.let(onStatus)
    }

    fun stopSync() {
        deadline.stop()
        mainHandler.removeCallbacks(stopRunnable)
        running.set(false)
        runCatching { advertiseCallback?.let { adapter?.bluetoothLeAdvertiser?.stopAdvertising(it) } }
        advertiseCallback = null
        runCatching { scanCallback?.let { adapter?.bluetoothLeScanner?.stopScan(it) } }
        scanCallback = null
        runCatching { activeGatt?.close() }
        activeGatt = null
        runCatching { gattServer?.close() }
        gattServer = null
        serverAssemblers.clear()
        clientAssembler.reset()
        serverReplies.clear()
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("7a8b0001-6f2d-4c1a-9e3b-5f0c1d2e3a4b")
        val CHAR_TX_UUID: UUID = UUID.fromString("7a8b0002-6f2d-4c1a-9e3b-5f0c1d2e3a4b")
        val CHAR_RX_UUID: UUID = UUID.fromString("7a8b0003-6f2d-4c1a-9e3b-5f0c1d2e3a4b")

        fun requiredPermissions(): Array<String> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_ADVERTISE
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
    }
}
