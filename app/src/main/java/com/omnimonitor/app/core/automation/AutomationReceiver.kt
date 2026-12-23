package com.omnimonitor.app.core.automation

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.omnimonitor.app.core.monitoring.LiveMonitorService
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import org.json.JSONObject

/**
 * Typed Automation Contract for Tasker, Termux, and adb.
 */
class AutomationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_GET_SNAPSHOT -> {
                val batt = BatteryTelemetry(context).sample()
                val net = NetworkTelemetry(context).sample()
                val radio = RadioTelemetry(context).sample()
                val json = JSONObject().apply {
                    put("batteryPercent", batt.levelPercent)
                    put("batteryStatus", batt.statusLabel)
                    put("powerWatts", batt.powerWatts)
                    put("activeTransport", radio.activeTransport)
                    put("mobileBytes24h", net.mobileBytes24h)
                    put("wifiBytes24h", net.wifiBytes24h)
                }.toString()
                if (isOrderedBroadcast) {
                    resultCode = Activity.RESULT_OK
                    resultData = json
                }
            }
            ACTION_TOGGLE_LIVE_MONITOR -> {
                val enable = intent.getBooleanExtra(EXTRA_ENABLE, true)
                val svcIntent = Intent(context, LiveMonitorService::class.java).apply {
                    this.action = if (enable) LiveMonitorService.ACTION_START else LiveMonitorService.ACTION_STOP
                }
                if (enable) context.startForegroundService(svcIntent) else context.startService(svcIntent)
                if (isOrderedBroadcast) {
                    resultCode = Activity.RESULT_OK
                    resultData = "{\"liveMonitor\":$enable}"
                }
            }
        }
    }

    companion object {
        const val ACTION_GET_SNAPSHOT = "com.omnimonitor.app.ACTION_GET_SNAPSHOT"
        const val ACTION_TOGGLE_LIVE_MONITOR = "com.omnimonitor.app.ACTION_TOGGLE_LIVE_MONITOR"
        const val EXTRA_ENABLE = "extra_enable"
    }
}
