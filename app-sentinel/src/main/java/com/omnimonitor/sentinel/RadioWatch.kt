package com.omnimonitor.sentinel

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class RadioReading(
    val atMs: Long,
    val generation: String,
    val cellKey: String? = null,
    /** False only when a 2G cell has not been used by this phone before today. Null when the cell is hidden. */
    val knownCell: Boolean? = null,
    val signalDbm: Int? = null,
    val neighbors: Int? = null
)

/** What to remember between two readings of one SIM. */
data class RadioState(
    val lastModern: String? = null,
    val leftModernAtMs: Long? = null,
    /** Set only while the monitor watches without a break. Otherwise the time of a change is not known. */
    val watchId: String? = null
)

data class RfIntegrityResult(
    val networkGeneration: String,
    val downgradedTo2G: Boolean,
    val newCell: Boolean,
    val cellSummary: String,
    val severity: SurveillanceSeverity
)

/** Judges 2G by how the phone got there. Ordinary 2G coverage and its cell changes are not a warning. */
object RadioRules {
    private const val DOWNGRADE_WINDOW_MS = 120_000L
    private const val STRONG_DBM = -50
    private val MODERN = setOf("5G", "4G LTE")

    fun next(before: RadioState, reading: RadioReading, watchId: String?): Pair<RadioState, RfIntegrityResult> {
        val generation = reading.generation
        val unbroken = watchId != null && watchId == before.watchId
        val state = when {
            generation in MODERN -> RadioState(lastModern = generation, watchId = watchId)
            before.lastModern == null || !unbroken -> RadioState(watchId = watchId)
            else -> before.copy(leftModernAtMs = before.leftModernAtMs ?: reading.atMs)
        }
        val is2g = generation == "2G"
        val downgraded = is2g && state.leftModernAtMs?.let { reading.atMs - it <= DOWNGRADE_WINDOW_MS } == true
        val newCell = is2g && reading.knownCell == false
        val signs = if (!is2g) emptyList() else listOfNotNull(
            "a cell this phone has not used before".takeIf { newCell },
            "no neighbour cells".takeIf { reading.neighbors == 0 },
            "very strong signal (${reading.signalDbm} dBm)".takeIf { reading.signalDbm != null && reading.signalDbm in STRONG_DBM..-1 }
        )
        val severity = when {
            downgraded && signs.size >= 2 -> SurveillanceSeverity.CRITICAL
            downgraded || signs.size >= 2 -> SurveillanceSeverity.WARNING
            else -> SurveillanceSeverity.INFO
        }
        val hidden = if (!is2g) emptyList() else listOfNotNull(
            "cell".takeIf { reading.cellKey == null },
            "signal".takeIf { reading.signalDbm == null },
            "neighbours".takeIf { reading.neighbors == null }
        )
        val summary = buildString {
            append("Current: $generation")
            reading.cellKey?.let { append(" ($it)") }
            if (downgraded) append(" • Dropped from ${state.lastModern} to 2G within two minutes")
            if (signs.isNotEmpty()) append(" • ${signs.joinToString(", ")}")
            if (hidden.isNotEmpty()) append(" • This phone does not report: ${hidden.joinToString(", ")}")
        }
        return state to RfIntegrityResult(generation, downgraded, newCell, summary, severity)
    }
}

object RadioWatch {
    private const val PREFS = "omnisentinel_radio"
    private const val MAX_KNOWN_CELLS = 300
    private val lock = Mutex()
    private val process = UUID.randomUUID().toString()

    /** Reads every SIM. The new state is kept only after [onResult] has stored what was found. */
    suspend fun check(context: Context, watching: Boolean, nowMs: Long = System.currentTimeMillis(), onResult: suspend (List<RfIntegrityResult>) -> Unit): List<RfIntegrityResult> =
        lock.withLock {
            if (!granted(context, Manifest.permission.READ_PHONE_STATE)) {
                return listOf(RfIntegrityResult("Permission Needed", false, false, "Grant Phone permission to check for 2G downgrades", SurveillanceSeverity.INFO))
            }
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val known = prefs.getStringSet("cells", emptySet()).orEmpty().associate { it.substringBefore('|') to it.substringAfter('|').toLong() }.toMutableMap()
            val edit = prefs.edit()
            val results = read(context, nowMs).map { (sim, raw) ->
                val firstSeen = raw.cellKey?.takeIf { raw.generation == "2G" }?.let { known.getOrPut(it) { nowMs } }
                val reading = raw.copy(knownCell = firstSeen?.let { nowMs - it >= FindingSink.DAY_MS })
                val before = RadioState(
                    lastModern = prefs.getString("$sim.modern", null),
                    leftModernAtMs = prefs.getLong("$sim.left", 0L).takeIf { it != 0L },
                    watchId = prefs.getString("$sim.watch", null)
                )
                val (state, result) = RadioRules.next(before, reading, process.takeIf { watching })
                edit.putString("$sim.modern", state.lastModern).putLong("$sim.left", state.leftModernAtMs ?: 0L).putString("$sim.watch", state.watchId)
                result
            }
            onResult(results)
            edit.putStringSet("cells", known.entries.sortedByDescending { it.value }.take(MAX_KNOWN_CELLS).map { "${it.key}|${it.value}" }.toSet()).apply()
            results
        }

    fun findings(results: List<RfIntegrityResult>): List<Finding> = results.filter { it.severity != SurveillanceSeverity.INFO }.map {
        Finding(
            category = "RF_INTEGRITY",
            subject = "Mobile network",
            fingerprint = if (it.downgradedTo2G) "downgrade" else "cell",
            title = if (it.downgradedTo2G) "Sudden drop to 2G" else "Unusual 2G cell",
            detail = it.cellSummary,
            severity = it.severity,
            recurs = true,
            evidenceSource = "TelephonyManager",
            limitations = "Weak coverage also moves a phone to 2G. A false tower usually shows several of these signs at once."
        )
    }

    @SuppressLint("MissingPermission")
    private fun read(context: Context, nowMs: Long): List<Pair<Int, RadioReading>> {
        val manager = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        val sims = runCatching { context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList }.getOrNull().orEmpty()
            .map { it.subscriptionId }.ifEmpty { listOf(SubscriptionManager.getDefaultSubscriptionId()) }
        val cells = if (granted(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            runCatching { manager.allCellInfo }.getOrNull().orEmpty()
        } else emptyList()
        return sims.map { sim ->
            val phone = if (sims.size == 1) manager else manager.createForSubscriptionId(sim)
            val registered = cells.filter { it.isRegistered }
            // The list mixes both SIMs. The operator number tells them apart.
            val cell = registered.singleOrNull()?.takeIf { sims.size == 1 } ?: registered.filter { operatorOf(it) == phone.networkOperator }.firstOrNull()
            sim to RadioReading(
                atMs = nowMs,
                generation = generation(runCatching { phone.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)),
                cellKey = cell?.let { key(it) },
                signalDbm = (cell as? CellInfoGsm)?.cellSignalStrength?.dbm,
                neighbors = if (cell == null) null else cells.count { !it.isRegistered }
            )
        }
    }

    private fun operatorOf(cell: CellInfo): String? = when (cell) {
        is CellInfoLte -> cell.cellIdentity.run { mccString + mncString }
        is CellInfoGsm -> cell.cellIdentity.run { mccString + mncString }
        is CellInfoNr -> (cell.cellIdentity as android.telephony.CellIdentityNr).run { mccString + mncString }
        else -> null
    }

    private fun key(cell: CellInfo): String? = when (cell) {
        is CellInfoNr -> (cell.cellIdentity as android.telephony.CellIdentityNr).let { "NR:${it.nci}:${it.pci}" }
        is CellInfoLte -> cell.cellIdentity.let { "LTE:${it.ci}:${it.pci}" }
        is CellInfoGsm -> cell.cellIdentity.let { "GSM:${it.cid}:${it.lac}" }
        else -> null
    }

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun generation(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G"
        TelephonyManager.NETWORK_TYPE_LTE -> "4G LTE"
        TelephonyManager.NETWORK_TYPE_UMTS,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_HSUPA,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GSM -> "2G"
        else -> "Unknown"
    }
}
