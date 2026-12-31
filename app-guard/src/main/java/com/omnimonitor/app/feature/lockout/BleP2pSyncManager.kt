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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin bounded chunking codec for BLE GATT transfers of OMNI_FRAME_V2 payloads.
 * Header format per chunk: [seqIdx (0..63), totalChunks (1..64), payload...]
 */
object BleChunkCodec {
    const val MAX_CHUNKS = 64
    const val DEFAULT_CHUNK_PAYLOAD = 180

    fun encodeChunks(frameBytes: ByteArray, chunkPayloadSize: Int = DEFAULT_CHUNK_PAYLOAD): List<ByteArray> {
        if (frameBytes.isEmpty() || frameBytes.size > P2pSyncProtocol.MAX_FRAME_BYTES) return emptyList()
        val safeSize = chunkPayloadSize.coerceIn(16, 480)
        val total = ((frameBytes.size + safeSize - 1) / safeSize)
        if (total > MAX_CHUNKS) return emptyList()
        val out = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * safeSize
            val end = minOf(start + safeSize, frameBytes.size)
            val chunk = ByteArray(2 + (end - start))
            chunk[0] = i.toByte()
            chunk[1] = total.toByte()
            System.arraycopy(frameBytes, start, chunk, 2, end - start)
            out.add(chunk)
        }
        return out
    }
}

class BleChunkAssembler {
    private var expectedTotal = -1
    private var lastActivityMs = 0L
    private val chunks = mutableMapOf<Int, ByteArray>()

    @Synchronized
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        lastActivityMs > 0L && (nowMs - lastActivityMs) > 30_000L

    @Synchronized
    fun reset() {
        expectedTotal = -1
        lastActivityMs = 0L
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
        val seq = packet[0].toInt() and 0xFF
        val total = packet[1].toInt() and 0xFF
        if (total !in 1..BleChunkCodec.MAX_CHUNKS || seq !in 0 until total) {
            reset()
            return null
        }
        if (expectedTotal == -1) expectedTotal = total
        if (expectedTotal != total) {
            reset()
            return null
        }
        chunks[seq] = packet.copyOfRange(2, packet.size)
        if (chunks.size == expectedTotal) {
            val totalBytes = (0 until expectedTotal).sumOf { chunks[it]?.size ?: 0 }
            if (totalBytes > P2pSyncProtocol.MAX_FRAME_BYTES) {
                reset()
                return null
            }
            val merged = ByteArray(totalBytes)
            var offset = 0
            for (i in 0 until expectedTotal) {
                val part = chunks[i] ?: run { reset(); return null }
                System.arraycopy(part, 0, merged, offset, part.size)
                offset += part.size
            }
            reset()
            return merged
        }
        return null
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
    private val serverReplyQueues = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<ByteArray>>()
    private val stopRunnable = Runnable { stopSync() }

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
                                val outbound = P2pSyncQueue.peekAll(context)
                                val reply = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                                val replyChunks = BleChunkCodec.encodeChunks(reply.toByteArray(Charsets.UTF_8))
                                val q = ArrayDeque<ByteArray>().apply { addAll(replyChunks) }
                                serverReplyQueues[device.address] = q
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
                        val q = serverReplyQueues[device.address]
                        val wasNonEmpty = q != null && q.isNotEmpty()
                        val nextChunk = if (wasNonEmpty) q!!.removeFirst() else ByteArray(0)
                        if (wasNonEmpty && q!!.isEmpty()) {
                            P2pSyncQueue.clear(context)
                            serverReplyQueues.remove(device.address)
                        }
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, nextChunk)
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

        mainHandler.removeCallbacks(stopRunnable)
        mainHandler.postDelayed(stopRunnable, timeoutMs.toLong())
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
                private var negotiatedPayloadSize = BleChunkCodec.DEFAULT_CHUNK_PAYLOAD
                private var txCharRef: BluetoothGattCharacteristic? = null
                private var rxCharRef: BluetoothGattCharacteristic? = null

                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        runCatching { gatt.close() }
                        if (activeGatt == gatt) activeGatt = null
                        return
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        gatt.requestMtu(247)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        runCatching { gatt.close() }
                        if (activeGatt == gatt) activeGatt = null
                    }
                }

                override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                    negotiatedPayloadSize = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                        (mtu - 5).coerceIn(18, 480)
                    } else {
                        18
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
                    val outbound = P2pSyncQueue.peekAll(context)
                    val frame = P2pSyncProtocol.encodeAuthenticated(pairId, outbound, secretBytes, nowUtc)
                    chunks = BleChunkCodec.encodeChunks(frame.toByteArray(Charsets.UTF_8), negotiatedPayloadSize)
                    chunkIdx = 0
                    if (chunks.isNotEmpty()) {
                        writeChunk(gatt, tx, chunks[0])
                    } else {
                        gatt.disconnect()
                    }
                }

                override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                    chunkIdx++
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
                        val merged = clientAssembler.offer(raw)
                        if (merged == null) {
                            gatt.readCharacteristic(characteristic)
                            return
                        }
                        val nowUtc = TrustedTimeClock.now().trustedUtcMs
                        P2pSyncProtocol.decodeAuthenticated(String(merged, Charsets.UTF_8), secretBytes, nowUtc)?.let { env ->
                            if (env.pairId == pairId) {
                                processTokens(env.tokens, onStatus)
                                if (chunks.isNotEmpty()) {
                                    P2pSyncQueue.clear(context)
                                }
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

    private fun processTokens(tokens: List<String>, onStatus: (String) -> Unit) {
        if (tokens.isEmpty()) return
        val dao = AppDatabase.getInstance(context).lockDao()
        val nowUtc = TrustedTimeClock.now().trustedUtcMs
        runBlocking {
            tokens.forEach { tok ->
                when (val outcome = QrPairingAndCommandHandler.handleScannedPayload(context, dao, tok, nowUtc, ownerAuthorized = false)) {
                    is QrFamilyOutcome.CommandApplied -> onStatus(outcome.message)
                    is QrFamilyOutcome.ChildRequestReceived -> {
                        ParentCommandEngine.savePendingChildRequest(context, outcome.request)
                        OmniNotificationRouter.postTimeRequestWithActions(
                            context = context,
                            sequence = outcome.request.sequence,
                            requestedMinutes = outcome.request.requestedMinutes,
                            reason = outcome.request.reason
                        )
                        onStatus("BLE request: +${outcome.request.requestedMinutes}m")
                    }
                    else -> {}
                }
            }
        }
    }

    fun stopSync() {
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
        serverReplyQueues.clear()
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
