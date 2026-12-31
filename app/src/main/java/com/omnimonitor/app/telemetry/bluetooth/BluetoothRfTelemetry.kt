package com.omnimonitor.app.telemetry.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

data class BleBeaconEntry(
    val address: String,
    val name: String,
    val rssiDbm: Int
)

data class BluetoothRfSnapshot(
    val bluetoothState: String = "Unavailable",
    val bleSupported: Boolean = false,
    val leAudioSupported: String = "Unknown",
    val bondedDevices: List<String> = emptyList(),
    val needsBluetoothPermission: Boolean = false,
    val nfcState: String = "Not present",
    val isScanningBle: Boolean = false,
    val scanNote: String? = null,
    val bleBeacons: List<BleBeaconEntry> = emptyList()
)

class BluetoothRfTelemetry(private val context: Context, private val onUpdate: () -> Unit = {}) {
    @Volatile
    private var activeCallback: ScanCallback? = null

    @Volatile
    private var scanNote: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val stopAfterLimit = Runnable { stopBleScan() }
    private val discovered = linkedMapOf<String, BleBeaconEntry>()

    @SuppressLint("MissingPermission")
    fun sample(): BluetoothRfSnapshot {
        val adapter = adapter()
        if (adapter?.isEnabled != true && activeCallback != null) {
            // Android ends the scan when Bluetooth is turned off.
            activeCallback = null
            scanNote = "The scan ended because Bluetooth was turned off."
            handler.removeCallbacks(stopAfterLimit)
        }

        val hasBtPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val btState = when {
            adapter == null -> "No Bluetooth Adapter"
            adapter.isEnabled -> "Enabled"
            else -> "Disabled"
        }

        val bonded = if (adapter != null && hasBtPerm) {
            try {
                adapter.bondedDevices.map { "${it.name ?: "Unknown"} (${it.address})" }
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val leAudio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && adapter != null) {
            when (adapter.isLeAudioSupported) {
                1 -> "Supported"
                else -> "Unsupported"
            }
        } else {
            "API < 33"
        }

        val nfcAdapter = NfcAdapter.getDefaultAdapter(context)
        val nfcState = when {
            nfcAdapter == null -> "No NFC Hardware"
            nfcAdapter.isEnabled -> "Enabled"
            else -> "Disabled"
        }

        val beaconsSnapshot = synchronized(discovered) {
            discovered.values.sortedByDescending { it.rssiDbm }
        }

        return BluetoothRfSnapshot(
            bluetoothState = btState,
            bleSupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            leAudioSupported = leAudio,
            bondedDevices = bonded,
            needsBluetoothPermission = adapter != null && !hasBtPerm,
            nfcState = nfcState,
            isScanningBle = activeCallback != null,
            scanNote = scanNote,
            bleBeacons = beaconsSnapshot
        )
    }

    fun toggleBleScan() = if (activeCallback != null) stopBleScan() else startBleScan()

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val scanner = adapter()?.bluetoothLeScanner
        if (scanner == null) {
            finish("Turn Bluetooth on to scan.")
            return
        }
        val hasScanPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        if (!hasScanPerm) {
            finish("Scanning needs the Nearby devices permission.")
            return
        }

        synchronized(discovered) { discovered.clear() }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val addr = result.device?.address ?: return
                val name = result.scanRecord?.deviceName ?: "BLE Beacon"
                synchronized(discovered) {
                    if (discovered.size >= 100 && addr !in discovered) {
                        discovered.keys.firstOrNull()?.let { discovered.remove(it) }
                    }
                    discovered[addr] = BleBeaconEntry(addr, name, result.rssi)
                }
                onUpdate()
            }

            override fun onScanFailed(errorCode: Int) = finish("The scan failed (code $errorCode).")
        }
        activeCallback = cb
        scanNote = null
        handler.postDelayed(stopAfterLimit, SCAN_LIMIT_MS)
        try {
            scanner.startScan(cb)
        } catch (e: Exception) {
            finish("The scan did not start: ${e.message}")
        }
        onUpdate()
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        val cb = activeCallback ?: return
        // There is no scanner while Bluetooth is off, and then Android has ended the scan already.
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) }
        finish(null)
    }

    private fun finish(note: String?) {
        activeCallback = null
        scanNote = note
        handler.removeCallbacks(stopAfterLimit)
        onUpdate()
    }

    private fun adapter() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    companion object {
        const val SCAN_LIMIT_MS = 60_000L
    }
}
