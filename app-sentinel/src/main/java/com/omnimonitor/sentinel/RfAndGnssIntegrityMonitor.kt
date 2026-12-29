package com.omnimonitor.sentinel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssMeasurementsEvent
import android.location.Location
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import kotlin.math.abs

data class GnssIntegrityResult(
    val isMockLocation: Boolean,
    val agcCn0Anomaly: Boolean,
    val clockJumpAnomaly: Boolean,
    val summary: String,
    val severity: SurveillanceSeverity
)

data class RfIntegrityResult(
    val networkGeneration: String,
    val downgradedTo2G: Boolean,
    val cellIdentityJump: Boolean,
    val cellSummary: String,
    val severity: SurveillanceSeverity
)

data class KeyAttestationStatus(
    val supported: Boolean,
    val insideSecureHardware: Boolean,
    val detail: String
)

object GnssSpoofDetector {
    fun isLocationMock(location: Location): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
    }

    /**
     * Pure-JVM heuristic analyzing GNSS measurement AGC & C/N0 flatness and clock discontinuities.
     * Spoofers frequently transmit uniform-power synthetic signals (very low C/N0 spread + abnormal AGC)
     * or introduce abrupt GnssClock hardware discontinuity jumps.
     */
    fun analyzeMeasurements(
        cn0DbHzList: List<Double>,
        agcDbList: List<Double>,
        clockDiscontinuityDelta: Int,
        mockFlag: Boolean = false
    ): GnssIntegrityResult {
        val cn0Spread = if (cn0DbHzList.size >= 4) {
            (cn0DbHzList.maxOrNull() ?: 0.0) - (cn0DbHzList.minOrNull() ?: 0.0)
        } else null
        val avgAgc = if (agcDbList.isNotEmpty()) agcDbList.average() else null
        val agcCn0Anomaly = (cn0Spread != null && cn0Spread < 1.2 && (cn0DbHzList.average() > 35.0)) ||
            (avgAgc != null && avgAgc < -12.0)
        val clockJump = abs(clockDiscontinuityDelta) > 0

        val severity = when {
            mockFlag -> SurveillanceSeverity.CRITICAL
            agcCn0Anomaly && clockJump -> SurveillanceSeverity.CRITICAL
            agcCn0Anomaly || clockJump -> SurveillanceSeverity.WARNING
            else -> SurveillanceSeverity.INFO
        }
        val summary = buildString {
            if (mockFlag) append("Mock location provider active. ")
            if (agcCn0Anomaly) append("Uniform C/N0 or abnormal AGC detected. ")
            if (clockJump) append("GnssClock discontinuity jump ($clockDiscontinuityDelta). ")
            if (isEmpty()) append("GNSS signals nominal")
        }.trim()

        return GnssIntegrityResult(
            isMockLocation = mockFlag,
            agcCn0Anomaly = agcCn0Anomaly,
            clockJumpAnomaly = clockJump,
            summary = summary,
            severity = severity
        )
    }

    fun analyzeEvent(event: GnssMeasurementsEvent, previousClockDiscontinuity: Int?): Pair<GnssIntegrityResult, Int> {
        val cn0s = event.measurements.map { it.cn0DbHz }
        val agcs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            event.measurements.mapNotNull { m ->
                if (m.hasAutomaticGainControlLevelDb()) m.automaticGainControlLevelDb else null
            }
        } else emptyList()
        val discCount = event.clock.hardwareClockDiscontinuityCount
        val delta = if (previousClockDiscontinuity != null) discCount - previousClockDiscontinuity else 0
        return analyzeMeasurements(cn0s, agcs, delta, mockFlag = false) to discCount
    }
}

object RfAndGnssIntegrityMonitor {
    private const val PREFS_NAME = "omnisentinel_rf_state"
    private const val KEY_LAST_CELL = "last_cell_key"
    private const val KEY_LAST_GEN = "last_gen"

    @Volatile
    private var lastCellKey: String? = null
    @Volatile
    private var lastGeneration: String? = null

    fun inspectCellAndDowngrade(context: Context): RfIntegrityResult {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return RfIntegrityResult("Unavailable", false, false, "TelephonyManager unavailable", SurveillanceSeverity.INFO)

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (lastGeneration == null) lastGeneration = prefs.getString(KEY_LAST_GEN, null)
        if (lastCellKey == null) lastCellKey = prefs.getString(KEY_LAST_CELL, null)

        val hasPhone = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasPhone) {
            return RfIntegrityResult("Permission Needed", false, false, "Grant READ_PHONE_STATE to check 2G downgrade", SurveillanceSeverity.INFO)
        }

        val netType = runCatching { tm.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)
        val gen = networkGenLabel(netType)
        val currentCellKey = if (hasLoc) {
            runCatching {
                tm.allCellInfo.firstOrNull { it.isRegistered }?.let { info ->
                    when (info) {
                        is CellInfoNr -> (info.cellIdentity as? CellIdentityNr)?.let { "NR:${it.nci}:${it.pci}" }
                        is CellInfoLte -> (info.cellIdentity as? CellIdentityLte)?.let { "LTE:${it.ci}:${it.pci}" }
                        is CellInfoGsm -> (info.cellIdentity as? CellIdentityGsm)?.let { "GSM:${it.cid}:${it.lac}" }
                        else -> null
                    }
                }
            }.getOrNull()
        } else null

        val result = evaluateCellTransition(
            previousGen = lastGeneration,
            currentGen = gen,
            previousCellKey = lastCellKey,
            currentCellKey = currentCellKey
        )
        lastGeneration = gen
        if (currentCellKey != null) lastCellKey = currentCellKey
        prefs.edit()
            .putString(KEY_LAST_GEN, gen)
            .apply { if (currentCellKey != null) putString(KEY_LAST_CELL, currentCellKey) }
            .apply()
        return result
    }

    fun evaluateCellTransition(
        previousGen: String?,
        currentGen: String,
        previousCellKey: String?,
        currentCellKey: String?
    ): RfIntegrityResult {
        val downgradedTo2G = (previousGen == "5G" || previousGen == "4G LTE") && currentGen == "2G"
        val cellJump = previousCellKey != null && currentCellKey != null &&
            previousCellKey.substringBefore(":") == currentCellKey.substringBefore(":") &&
            previousCellKey != currentCellKey &&
            currentGen == "2G"

        val severity = when {
            downgradedTo2G || cellJump -> SurveillanceSeverity.CRITICAL
            currentGen == "2G" -> SurveillanceSeverity.WARNING
            else -> SurveillanceSeverity.INFO
        }
        val summary = buildString {
            append("Current: $currentGen")
            if (currentCellKey != null) append(" ($currentCellKey)")
            if (downgradedTo2G) append(" • ALERT: $previousGen -> 2G downgrade (IMSI-catcher signature)")
            if (cellJump) append(" • ALERT: Unexpected 2G CellIdentity jump")
        }
        return RfIntegrityResult(currentGen, downgradedTo2G, cellJump, summary, severity)
    }

    fun checkHardwareKeyAttestation(): KeyAttestationStatus = runCatching {
        val alias = "omnisentinel_attest_probe"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(alias)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge("omnisentinel-challenge".toByteArray())
            kpg.initialize(builder.build())
            kpg.generateKeyPair()
        }
        val entry = ks.getEntry(alias, null) as? KeyStore.PrivateKeyEntry
            ?: return KeyAttestationStatus(false, false, "Attestation key entry missing")
        val factory = KeyFactory.getInstance(entry.privateKey.algorithm, "AndroidKeyStore")
        val keyInfo = factory.getKeySpec(entry.privateKey, KeyInfo::class.java)
        val secureHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else {
            @Suppress("DEPRECATION")
            keyInfo.isInsideSecureHardware
        }
        val chainLen = ks.getCertificateChain(alias)?.size ?: 0
        KeyAttestationStatus(
            supported = chainLen >= 2,
            insideSecureHardware = secureHw,
            detail = "SecureHardware=$secureHw • AttestationChain=$chainLen certs"
        )
    }.getOrElse {
        KeyAttestationStatus(false, false, "Attestation unavailable: ${it.message}")
    }

    @Suppress("DEPRECATION")
    private fun networkGenLabel(type: Int): String = when (type) {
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
