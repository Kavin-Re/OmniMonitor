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
    val bleBeacons: List<BleBeaconEntry> = emptyList()
)

class BluetoothRfTelemetry(private val context: Context) {
    private var activeCallback: ScanCallback? = null
    private val discovered = linkedMapOf<String, BleBeaconEntry>()

    @SuppressLint("MissingPermission")
    fun sample(isScanning: Boolean = activeCallback != null): BluetoothRfSnapshot {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter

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
            isScanningBle = isScanning,
            bleBeacons = beaconsSnapshot
        )
    }

    @SuppressLint("MissingPermission")
    fun toggleBleScan(onUpdate: () -> Unit): Boolean {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = bm?.adapter?.bluetoothLeScanner ?: return false
        if (activeCallback != null) {
            try {
                scanner.stopScan(activeCallback)
            } catch (_: Exception) {
            }
            activeCallback = null
            onUpdate()
            return false
        }

        val hasScanPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        if (!hasScanPerm) return false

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
        }
        activeCallback = cb
        try {
            scanner.startScan(cb)
        } catch (_: Exception) {
            activeCallback = null
        }
        onUpdate()
        return activeCallback != null
    }
}
