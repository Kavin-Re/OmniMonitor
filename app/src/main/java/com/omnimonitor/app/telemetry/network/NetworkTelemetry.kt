package com.omnimonitor.app.telemetry.network

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.SystemClock
import com.omnimonitor.app.core.PermissionChecker

data class AppNetworkUsage(
    val packageName: String,
    val appName: String,
    val rxBytes: Long,
    val txBytes: Long,
    val foregroundBytes: Long = 0L,
    val backgroundBytes: Long = 0L
) {
    val totalBytes: Long get() = rxBytes + txBytes
}

data class NetworkSnapshot(
    val rxBytesPerSec: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val wifiBytes24h: Long = 0L,
    val mobileBytes24h: Long = 0L,
    val rollingAvgBytesPerHour: Long = 0L,
    val topApps: List<AppNetworkUsage> = emptyList(),
    val hasUsagePermission: Boolean = false
)

class NetworkTelemetry(private val context: Context) {
    private var lastRxBytes: Long = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
    private var lastTxBytes: Long = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
    private var lastSampleTimeMs: Long = SystemClock.elapsedRealtime()

    fun sample(): NetworkSnapshot {
        val nowMs = SystemClock.elapsedRealtime()
        val currentRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
        val currentTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
        val elapsedMs = (nowMs - lastSampleTimeMs).coerceAtLeast(1L)

        val rxSpeed = ((currentRx - lastRxBytes).coerceAtLeast(0L) * 1000L) / elapsedMs
        val txSpeed = ((currentTx - lastTxBytes).coerceAtLeast(0L) * 1000L) / elapsedMs

        lastRxBytes = currentRx
        lastTxBytes = currentTx
        lastSampleTimeMs = nowMs

        val hasPerm = PermissionChecker.hasUsageStatsPermission(context)
        if (!hasPerm) {
            return NetworkSnapshot(
                rxBytesPerSec = rxSpeed,
                txBytesPerSec = txSpeed,
                hasUsagePermission = false
            )
        }

        val end = System.currentTimeMillis()
        val start = end - 24L * 60L * 60L * 1000L
        val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager

        val wifiTotal = queryBucketTotal(nsm, ConnectivityManager.TYPE_WIFI, start, end)
        val mobileTotal = queryBucketTotal(nsm, ConnectivityManager.TYPE_MOBILE, start, end)
        val topApps = queryTopApps(nsm, start, end)

        return NetworkSnapshot(
            rxBytesPerSec = rxSpeed,
            txBytesPerSec = txSpeed,
            wifiBytes24h = wifiTotal,
            mobileBytes24h = mobileTotal,
            rollingAvgBytesPerHour = (wifiTotal + mobileTotal) / 24L,
            topApps = topApps,
            hasUsagePermission = true
        )
    }

    private fun queryBucketTotal(
        nsm: NetworkStatsManager,
        networkType: Int,
        start: Long,
        end: Long
    ): Long {
        return try {
            val bucket = nsm.querySummaryForDevice(networkType, null, start, end)
            bucket.rxBytes + bucket.txBytes
        } catch (_: Exception) {
            0L
        }
    }

    private fun queryTopApps(
        nsm: NetworkStatsManager,
        start: Long,
        end: Long
    ): List<AppNetworkUsage> {
        val uidTotals = mutableMapOf<Int, LongArray>() // [rx, tx, fg, bg]
        listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE).forEach { type ->
            try {
                val stats: NetworkStats = nsm.querySummary(type, null, start, end)
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    val arr = uidTotals.getOrPut(bucket.uid) { LongArray(4) }
                    arr[0] += bucket.rxBytes
                    arr[1] += bucket.txBytes
                    val sum = bucket.rxBytes + bucket.txBytes
                    if (bucket.state == NetworkStats.Bucket.STATE_FOREGROUND) {
                        arr[2] += sum
                    } else {
                        arr[3] += sum
                    }
                }
                stats.close()
            } catch (_: Exception) {
                // Ignore unavailable network type
            }
        }

        val pm = context.packageManager
        return uidTotals.entries
            .map { (uid, arr) ->
                val pkg = pm.getPackagesForUid(uid)?.firstOrNull() ?: "uid:$uid"
                val label = resolveAppName(pm, pkg)
                AppNetworkUsage(pkg, label, arr[0], arr[1], arr[2], arr[3])
            }
            .filter { it.totalBytes > 0L }
            .sortedByDescending { it.totalBytes }
            .take(25)
    }

    private fun resolveAppName(pm: PackageManager, pkg: String): String {
        return try {
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            pkg
        }
    }
}
