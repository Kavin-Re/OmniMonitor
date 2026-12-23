package com.omnimonitor.app.telemetry.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Build
import androidx.core.content.ContextCompat

data class BluetoothRfSnapshot(
    val bluetoothState: String = "Unavailable",
    val bleSupported: Boolean = false,
    val leAudioSupported: String = "Unknown",
    val bondedDevices: List<String> = emptyList(),
    val needsBluetoothPermission: Boolean = false,
    val nfcState: String = "Not present"
)

class BluetoothRfTelemetry(private val context: Context) {
    @SuppressLint("MissingPermission")
    fun sample(): BluetoothRfSnapshot {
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

        return BluetoothRfSnapshot(
            bluetoothState = btState,
            bleSupported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            leAudioSupported = leAudio,
            bondedDevices = bonded,
            needsBluetoothPermission = adapter != null && !hasBtPerm,
            nfcState = nfcState
        )
    }
}
