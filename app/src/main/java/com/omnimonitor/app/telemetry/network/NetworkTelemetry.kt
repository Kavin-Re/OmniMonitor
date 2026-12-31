package com.omnimonitor.app.telemetry.network

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Build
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
    val hasUsagePermission: Boolean = false,
    /** False for the first reading, and for the one after a change of network. */
    val speedMeasured: Boolean = true
)

/** [source] names the network interface, because each one counts on its own. */
internal data class TrafficCounters(val source: String, val rxBytes: Long, val txBytes: Long)

class NetworkTelemetry internal constructor(
    private val context: Context,
    private val elapsedMs: () -> Long,
    private val counters: () -> TrafficCounters
) {
    constructor(context: Context) : this(context, SystemClock::elapsedRealtime, { readCounters(context) })

    private var previous: TrafficCounters? = null
    private var lastSampleTimeMs: Long = 0L
    @Volatile private var lastHeavyQueryMs: Long = 0L
    @Volatile private var cachedWifi24h: Long = 0L
    @Volatile private var cachedMobile24h: Long = 0L
    @Volatile private var cachedTopApps: List<AppNetworkUsage> = emptyList()

    @Synchronized
    fun sampleSpeedOnly(): NetworkSnapshot {
        val nowMs = elapsedMs()
        val current = counters()
        val before = previous?.takeIf { it.source == current.source }
        val elapsed = (nowMs - lastSampleTimeMs).coerceAtLeast(1L)
        val rxSpeed = before?.let { (current.rxBytes - it.rxBytes).coerceAtLeast(0L) * 1000L / elapsed } ?: 0L
        val txSpeed = before?.let { (current.txBytes - it.txBytes).coerceAtLeast(0L) * 1000L / elapsed } ?: 0L
        previous = current
        lastSampleTimeMs = nowMs

        return NetworkSnapshot(
            rxBytesPerSec = rxSpeed,
            txBytesPerSec = txSpeed,
            wifiBytes24h = cachedWifi24h,
            mobileBytes24h = cachedMobile24h,
            rollingAvgBytesPerHour = (cachedWifi24h + cachedMobile24h) / 24L,
            topApps = cachedTopApps,
            hasUsagePermission = PermissionChecker.hasUsageStatsPermission(context),
            speedMeasured = before != null
        )
    }

    @Synchronized
    fun sample(): NetworkSnapshot {
        val speedSnap = sampleSpeedOnly()
        if (!speedSnap.hasUsagePermission) {
            return speedSnap
        }

        val nowMs = elapsedMs()
        if (nowMs - lastHeavyQueryMs < 45_000L && lastHeavyQueryMs > 0L) {
            return speedSnap
        }
        lastHeavyQueryMs = nowMs

        val end = System.currentTimeMillis()
        val start = end - 24L * 60L * 60L * 1000L
        val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager

        val hasTelephony = context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val wifiTotal = queryBucketTotal(nsm, ConnectivityManager.TYPE_WIFI, start, end)
        val mobileTotal = if (hasTelephony) queryBucketTotal(nsm, ConnectivityManager.TYPE_MOBILE, start, end) else 0L
        val topApps = queryTopApps(nsm, start, end, hasTelephony)

        cachedWifi24h = wifiTotal
        cachedMobile24h = mobileTotal
        cachedTopApps = topApps

        return NetworkSnapshot(
            rxBytesPerSec = speedSnap.rxBytesPerSec,
            txBytesPerSec = speedSnap.txBytesPerSec,
            wifiBytes24h = wifiTotal,
            mobileBytes24h = mobileTotal,
            rollingAvgBytesPerHour = (wifiTotal + mobileTotal) / 24L,
            topApps = topApps,
            hasUsagePermission = true,
            speedMeasured = speedSnap.speedMeasured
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
        end: Long,
        hasTelephony: Boolean
    ): List<AppNetworkUsage> {
        val uidTotals = mutableMapOf<Int, LongArray>() // [rx, tx, fg, bg]
        val types = if (hasTelephony) {
            listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)
        } else {
            listOf(ConnectivityManager.TYPE_WIFI)
        }
        types.forEach { type ->
            var stats: NetworkStats? = null
            try {
                stats = nsm.querySummary(type, null, start, end)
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
            } catch (_: Exception) {
                // Ignore unavailable network type
            } finally {
                runCatching { stats?.close() }
            }
        }

        val pm = context.packageManager
        return uidTotals.entries
            .map { (uid, arr) ->
                val (pkg, label) = when (uid) {
                    NetworkStats.Bucket.UID_REMOVED -> "uid:removed" to "Removed Apps"
                    NetworkStats.Bucket.UID_TETHERING -> "uid:tethering" to "Hotspot / Tethering"
                    else -> {
                        val p = pm.getPackagesForUid(uid)?.firstOrNull() ?: "uid:$uid"
                        p to resolveAppName(pm, p)
                    }
                }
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

    private companion object {
        fun readCounters(context: Context): TrafficCounters {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val iface = cm?.getLinkProperties(cm.activeNetwork)?.interfaceName
            // The per-interface counters are public only from Android 12.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !iface.isNullOrBlank() && !iface.startsWith("clat")) {
                val rx = TrafficStats.getRxBytes(iface)
                val tx = TrafficStats.getTxBytes(iface)
                if (rx >= 0L && tx >= 0L) return TrafficCounters(iface, rx, tx)
            }
            return TrafficCounters(
                "all", TrafficStats.getTotalRxBytes().coerceAtLeast(0L), TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            )
        }
    }
}
