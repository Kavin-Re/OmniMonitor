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
    val detail: String,
    val verifiedBootFromTee: String? = null,
    val deviceLockedFromTee: Boolean? = null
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

    /**
     * Checks satellite elevation vs C/N0 flatness. Real sky satellites at low elevation (<25 deg)
     * have noticeably different C/N0 than zenith (>55 deg); a single-antenna spoofer produces flat C/N0.
     */
    fun analyzeGnssStatus(elevationsDeg: List<Float>, cn0List: List<Float>): GnssIntegrityResult {
        val pairs = elevationsDeg.zip(cn0List).filter { it.second > 0f }
        if (pairs.size < 6) {
            return GnssIntegrityResult(false, false, false, "Waiting for 6+ satellites", SurveillanceSeverity.INFO)
        }
        val hasLow = pairs.any { it.first < 25f }
        val hasHigh = pairs.any { it.first > 55f }
        val spread = (pairs.maxOf { it.second } - pairs.minOf { it.second }).toDouble()
        val flat = hasLow && hasHigh && spread < 2.0
        return GnssIntegrityResult(
            isMockLocation = false,
            agcCn0Anomaly = flat,
            clockJumpAnomaly = false,
            summary = if (flat) "Flat C/N0 across low & high satellite elevations (spoof signature)" else "Satellite elevation/power spread normal",
            severity = if (flat) SurveillanceSeverity.WARNING else SurveillanceSeverity.INFO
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
        val allCells = if (hasLoc) runCatching { tm.allCellInfo.orEmpty() }.getOrDefault(emptyList()) else emptyList()
        val neighborCount = if (hasLoc && allCells.isNotEmpty()) allCells.count { !it.isRegistered } else null
        val registeredCell = allCells.firstOrNull { it.isRegistered }
        val registered2gDbm = (registeredCell as? CellInfoGsm)?.cellSignalStrength?.dbm
        val currentCellKey = registeredCell?.let { info ->
            when (info) {
                is CellInfoNr -> (info.cellIdentity as? CellIdentityNr)?.let { "NR:${it.nci}:${it.pci}" }
                is CellInfoLte -> (info.cellIdentity as? CellIdentityLte)?.let { "LTE:${it.ci}:${it.pci}" }
                is CellInfoGsm -> (info.cellIdentity as? CellIdentityGsm)?.let { "GSM:${it.cid}:${it.lac}" }
                else -> null
            }
        }

        val result = evaluateCellTransition(
            previousGen = lastGeneration,
            currentGen = gen,
            previousCellKey = lastCellKey,
            currentCellKey = currentCellKey,
            neighborCount = neighborCount,
            registered2gDbm = registered2gDbm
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
        currentCellKey: String?,
        neighborCount: Int? = null,
        registered2gDbm: Int? = null
    ): RfIntegrityResult {
        val downgradedTo2G = (previousGen == "5G" || previousGen == "4G LTE") && currentGen == "2G"
        val cellJump = previousCellKey != null && currentCellKey != null &&
            previousCellKey.substringBefore(":") == currentCellKey.substringBefore(":") &&
            previousCellKey != currentCellKey &&
            currentGen == "2G"
        val isolated2gTower = currentGen == "2G" && neighborCount == 0
        val strong2gSignal = currentGen == "2G" && registered2gDbm != null && registered2gDbm in -49..-1

        val severity = when {
            downgradedTo2G || cellJump -> SurveillanceSeverity.CRITICAL
            currentGen == "2G" || isolated2gTower || strong2gSignal -> SurveillanceSeverity.WARNING
            else -> SurveillanceSeverity.INFO
        }
        val summary = buildString {
            append("Current: $currentGen")
            if (currentCellKey != null) append(" ($currentCellKey)")
            if (downgradedTo2G) append(" • ALERT: $previousGen -> 2G downgrade (IMSI-catcher signature)")
            if (cellJump) append(" • ALERT: Unexpected 2G CellIdentity jump")
            if (isolated2gTower) append(" • ALERT: 0 neighbor cells visible (isolated 2G tower)")
            if (strong2gSignal) append(" • ALERT: Abnormally strong 2G signal (${registered2gDbm} dBm)")
        }
        return RfIntegrityResult(currentGen, downgradedTo2G, cellJump, summary, severity)
    }

    fun parseRadioLogSilentSms(raw: String): Int {
        if (raw.isBlank()) return 0
        return raw.lineSequence().count { line ->
            val l = line.lowercase()
            l.contains("short message type 0") ||
                (l.contains("inboundsmshandler") && l.contains("type 0"))
        }
    }

    /**
     * Checks Android radio logcat buffer (via Shizuku when available) for Silent SMS Type 0 PDUs.
     * Deduplicates against the last seen radio log digest so repeat scans don't re-alert.
     */
    fun checkNewSilentSmsViaShizuku(context: Context): Int {
        if (!com.omnimonitor.app.core.shizuku.ShizukuShellExecutor.isShizukuAvailable()) return 0
        val (code, out) = com.omnimonitor.app.core.shizuku.ShizukuShellExecutor.run(
            "logcat -d -b radio -t 150 | grep -iE 'short message type 0|InboundSmsHandler.*type 0'"
        )
        if (code != 0 || out.isBlank()) return 0
        val hits = parseRadioLogSilentSms(out)
        if (hits <= 0) return 0
        val digest = out.trim().hashCode().toString()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString("last_silent_sms_digest", null) == digest) return 0
        prefs.edit().putString("last_silent_sms_digest", digest).apply()
        return hits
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
        val chain = ks.getCertificateChain(alias)
        val chainLen = chain?.size ?: 0
        val leafCert = chain?.firstOrNull() as? java.security.cert.X509Certificate
        val teeRoot = leafCert?.getExtensionValue(KEY_ATTESTATION_OID)?.let { parseKeyAttestationRootOfTrust(it) }
        KeyAttestationStatus(
            supported = chainLen >= 2,
            insideSecureHardware = secureHw,
            detail = "SecureHardware=$secureHw • AttestationChain=$chainLen certs" +
                (teeRoot?.let { " • TEE Boot=${it.first} (Locked=${it.second})" } ?: ""),
            verifiedBootFromTee = teeRoot?.first,
            deviceLockedFromTee = teeRoot?.second
        )
    }.getOrElse {
        KeyAttestationStatus(false, false, "Attestation unavailable: ${it.message}")
    }

    private const val KEY_ATTESTATION_OID = "1.3.6.1.4.1.11129.2.1.17"

    /**
     * Minimal DER parser for Android Key Attestation extension (OID 1.3.6.1.4.1.11129.2.1.17).
     * Extracts RootOfTrust (tag 704 inside teeEnforced / softwareEnforced AuthorizationList):
     * SEQUENCE { verifiedBootKey OCTET STRING, deviceLocked BOOLEAN, verifiedBootState ENUMERATED, ... }
     */
    fun parseKeyAttestationRootOfTrust(extensionDerWithOctetWrapper: ByteArray): Pair<String, Boolean>? = runCatching {
        val outer = readDerTlv(extensionDerWithOctetWrapper, 0) ?: return@runCatching null
        val seqBytes = if (outer.tag == 0x04) outer.value else extensionDerWithOctetWrapper
        val keyDesc = readDerTlv(seqBytes, 0) ?: return@runCatching null
        if (keyDesc.tag != 0x30) return@runCatching null

        val children = splitDerSequence(keyDesc.value)
        // AuthorizationList items are at indices 6 (softwareEnforced) and 7 (teeEnforced)
        val authLists = listOfNotNull(children.getOrNull(7), children.getOrNull(6))
        for (auth in authLists) {
            if (auth.tag != 0x30) continue
            for (field in splitDerSequence(auth.value)) {
                // Context-specific constructed tag [704] -> multi-byte tag 0xBF 0x85 0x40
                if (field.rawTag == 0xBF8540 || field.tagNumber == 704) {
                    val rotSeq = readDerTlv(field.value, 0) ?: continue
                    val rotFields = splitDerSequence(rotSeq.value)
                    val locked = rotFields.getOrNull(1)?.value?.firstOrNull()?.let { it != 0.toByte() } ?: continue
                    val bootInt = rotFields.getOrNull(2)?.value?.firstOrNull()?.toInt() ?: continue
                    val bootLabel = when (bootInt) {
                        0 -> "Verified (Green)"
                        1 -> "Self-Signed (Yellow)"
                        2 -> "Unverified / Unlocked (Orange)"
                        3 -> "Verification Failed (Red)"
                        else -> "Code $bootInt"
                    }
                    return@runCatching bootLabel to locked
                }
            }
        }
        null
    }.getOrNull()

    private data class DerTlv(val tag: Int, val rawTag: Int, val tagNumber: Int, val value: ByteArray, val nextOffset: Int)

    private fun readDerTlv(bytes: ByteArray, start: Int): DerTlv? {
        if (start >= bytes.size) return null
        var pos = start
        val first = bytes[pos++].toInt() and 0xFF
        var rawTag = first
        var tagNum = first and 0x1F
        if (tagNum == 0x1F) {
            tagNum = 0
            while (pos < bytes.size) {
                val b = bytes[pos++].toInt() and 0xFF
                rawTag = (rawTag shl 8) or b
                tagNum = (tagNum shl 7) or (b and 0x7F)
                if ((b and 0x80) == 0) break
            }
        }
        if (pos >= bytes.size) return null
        val lenByte = bytes[pos++].toInt() and 0xFF
        val len = if ((lenByte and 0x80) == 0) {
            lenByte
        } else {
            val numBytes = lenByte and 0x7F
            if (numBytes == 0 || numBytes > 4 || pos + numBytes > bytes.size) return null
            var v = 0
            repeat(numBytes) {
                v = (v shl 8) or (bytes[pos++].toInt() and 0xFF)
            }
            v
        }
        if (len < 0 || pos + len > bytes.size) return null
        return DerTlv(first, rawTag, tagNum, bytes.copyOfRange(pos, pos + len), pos + len)
    }

    private fun splitDerSequence(bytes: ByteArray): List<DerTlv> {
        val out = mutableListOf<DerTlv>()
        var pos = 0
        while (pos < bytes.size) {
            val item = readDerTlv(bytes, pos) ?: break
            out += item
            pos = item.nextOffset
        }
        return out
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
