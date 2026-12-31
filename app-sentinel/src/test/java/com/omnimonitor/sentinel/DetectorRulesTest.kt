package com.omnimonitor.sentinel

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecordingConfiguration
import android.media.audiofx.AudioEffect
import androidx.test.core.app.ApplicationProvider
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DetectorRulesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dialer = "com.google.android.dialer"

    private fun scan(vararg captures: ActiveAudioCaptureInfo, voip: Boolean = true, helpers: List<String> = emptyList()) =
        CallTappingDetector.evaluate(true, voip, dialer, captures.toList(), helpers)

    private fun severities(scan: CallScanResult) = scan.findings.map { it.severity }

    @Test
    fun onlyASecondNamedRecorderIsTapping() {
        val whatsapp = ActiveAudioCaptureInfo(7, "com.whatsapp")
        assertTrue(scan(whatsapp).findings.isEmpty())
        assertTrue(scan(ActiveAudioCaptureInfo(7, null)).findings.isEmpty())
        val tapped = scan(whatsapp, ActiveAudioCaptureInfo(1, "com.spy"))
        assertEquals(listOf(SurveillanceSeverity.CRITICAL), severities(tapped))
        assertEquals(listOf("com.spy"), tapped.findings.single().suspiciousPackages)
        assertTrue(scan(whatsapp, ActiveAudioCaptureInfo(1, "com.spy", isSilenced = true)).findings.isEmpty())
        assertEquals(listOf(SurveillanceSeverity.INFO), severities(scan(whatsapp, helpers = listOf("com.helper"))))

        val hidden = scan(ActiveAudioCaptureInfo(1, null), voip = false).findings.single()
        assertEquals(AtisClassification.INSUFFICIENT_EVIDENCE, AtisContextCorrelator.classifyCallFinding(hidden).classification)
        assertTrue(scan(ActiveAudioCaptureInfo(4, dialer), voip = false).findings.isEmpty())
    }

    private fun classify(pkg: String?, call: CallContext, screenOn: Boolean = true, silenced: Boolean = false) =
        AtisContextCorrelator.classifySensorEvent(
            SensorActivationEvent(0, "MICROPHONE", "mic", screenOn, pkg, SurveillanceSeverity.INFO, isClientSilenced = silenced),
            call, foregroundPackage = null, shizukuAvailable = true
        ).classification

    @Test
    fun aCallDoesNotExcuseAnotherRecorder() {
        val call = scan(ActiveAudioCaptureInfo(7, "com.whatsapp")).call
        assertEquals(AtisClassification.EXPECTED_CONSISTENT, classify("com.whatsapp", call, screenOn = false))
        assertEquals(AtisClassification.UNEXPLAINED, classify("com.spy", call))
        assertEquals(AtisClassification.INSUFFICIENT_EVIDENCE, classify(null, call, screenOn = false))
        val noCall = CallContext(isActive = false)
        assertEquals(AtisClassification.UNEXPLAINED, classify("com.spy", noCall, screenOn = false))
        assertEquals(AtisClassification.EXPECTED_CONSISTENT, classify("com.hotword", noCall, screenOn = false, silenced = true))
    }

    /** The line comes from Android's own code, so a changed format fails here. */
    private fun recorderLine(session: Int, pkg: String): String {
        val format = AudioFormat.Builder().setSampleRate(16_000).build()
        val effects = emptyArray<AudioEffect.Descriptor>()
        val config = ReflectionHelpers.callConstructor(
            AudioRecordingConfiguration::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 10_123),
            ClassParameter.from(Int::class.javaPrimitiveType, session),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(AudioFormat::class.java, format),
            ClassParameter.from(AudioFormat::class.java, format),
            ClassParameter.from(Int::class.javaPrimitiveType, 44),
            ClassParameter.from(String::class.java, pkg),
            ClassParameter.from(Int::class.javaPrimitiveType, 9),
            ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            ClassParameter.from(Int::class.javaPrimitiveType, 1),
            ClassParameter.from(effects.javaClass, effects),
            ClassParameter.from(effects.javaClass, effects)
        )
        return ReflectionHelpers.callStaticMethod(
            AudioRecordingConfiguration::class.java, "toLogFriendlyString", ClassParameter.from(AudioRecordingConfiguration::class.java, config)
        )
    }

    @Test
    @Config(sdk = [30, 34, 35])
    fun theMicrophoneIsNamedByItsSession() {
        val dump = """
            RecordActivityMonitor dump time: 10:00:00
            riid 7; active? true
              ${recorderLine(session = 41, pkg = "com.whatsapp")}
            riid 9; active? false
              ${recorderLine(session = 57, pkg = "com.old.client")}
            riid 11; active? true
              ${recorderLine(session = 65, pkg = "com.spy")}
            10:00 rec start riid:12 uid:10123 session:65 src:MIC pack:com.event.log
        """
        val snapshot = ShizukuAttributionSnapshot(audioClients = SensorAttribution.parseRecordingClients(dump))
        assertEquals("com.whatsapp", snapshot.micPackage(41))
        assertEquals("com.spy", snapshot.micPackage(65))
        assertNull(snapshot.micPackage(57))
        assertNull(snapshot.micPackage(99))
        assertNull(snapshot.copy(audioClients = snapshot.audioClients + RecordingClient(65, 1, "com.other")).micPackage(65))
    }

    @Test
    fun theCameraIsNamedByItsId() {
        val clients = SensorAttribution.parseCameraClients(
            """
            (Camera ID: 0, Cost: 100, PID: 811, Score: 0, State: 2User Id: 0, Client Package Name: com.chat, Conflicting Client Devices: {1, })
            (Camera ID: 1, Cost: 50, PID: 900, Score: 0, State: 2User Id: 0, Client Package Name: com.sec.android.app.camera, Conflicting Client Devices: {})
            12-30 10:00:00 : CONNECT device 2 client for package com.closed (PID 77)
            """
        )
        assertEquals(mapOf("0" to "com.chat", "1" to "com.sec.android.app.camera"), clients)
        assertEquals("com.cast", SensorAttribution.parseScreenCapture("Media Projection: \n(com.cast, uid=10200): TYPE_SCREEN_CAPTURE"))
        assertNull(SensorAttribution.parseScreenCapture("MEDIA PROJECTION MANAGER (dumpsys media_projection)\nMedia Projection: \nnull"))
    }

    @Test
    fun aRunningRecordingIsReportedAgainOnlyWhenItGetsWorse() {
        val open = OpenMicrophones()
        fun mic(id: Int, silenced: Boolean = false) = OpenMicrophones.Mic(id, 1, silenced)
        fun reported(vararg mics: OpenMicrophones.Mic, screenOn: Boolean = true, at: Long = 0) = open.update(mics.toList(), screenOn, at).toReport.map { it.sessionId }
        assertEquals(listOf(1), reported(mic(1)))
        assertEquals(listOf(2), reported(mic(1), mic(2, silenced = true)))
        assertEquals(listOf(1), reported(mic(1), mic(2, silenced = true), screenOn = false))
        assertEquals(listOf(2), reported(mic(1), mic(2), screenOn = false))
        assertEquals(emptyList<Int>(), reported(mic(1), mic(2), screenOn = false))
        assertEquals(listOf(1 to 0L), open.update(listOf(mic(2)), false, 9_000L).ended)
    }

    private fun radio(vararg steps: Pair<Long, String>, sign: (RadioReading) -> RadioReading = { it }, watch: (Int) -> String? = { "w" }): List<RfIntegrityResult> {
        var state = RadioState()
        return steps.mapIndexed { i, (seconds, generation) ->
            val (next, result) = RadioRules.next(state, sign(RadioReading(seconds * 1_000, generation, "$generation:$i", knownCell = true)), watch(i))
            state = next
            result
        }
    }

    @Test
    fun a2gDropIsSeenThroughAGapWithoutService() {
        assertTrue(radio(0L to "4G LTE", 30L to "Unknown", 60L to "2G").last().downgradedTo2G)
        assertTrue(radio(0L to "5G", 5_000L to "2G").last().downgradedTo2G)
        assertFalse(radio(0L to "4G LTE", 30L to "Unknown", 200L to "2G").last().downgradedTo2G)
        // The app was closed in between, so the time of the change is not known.
        assertFalse(radio(0L to "4G LTE", 9_000L to "2G", watch = { if (it == 0) "a" else "b" }).last().downgradedTo2G)
        assertFalse(radio(0L to "4G LTE", 9_000L to "2G", watch = { null }).last().downgradedTo2G)
    }

    @Test
    fun ordinary2gIsNotAWarning() {
        val drive = radio(*Array(10) { it * 60L to "2G" }, sign = { it.copy(neighbors = 3, signalDbm = -80) })
        assertTrue(drive.all { it.severity == SurveillanceSeverity.INFO })
        val falseTower: (RadioReading) -> RadioReading = { it.copy(knownCell = false, neighbors = 0, signalDbm = -45) }
        assertEquals(SurveillanceSeverity.CRITICAL, radio(0L to "4G LTE", 10L to "2G", sign = falseTower).last().severity)
        assertEquals(SurveillanceSeverity.WARNING, radio(0L to "4G LTE", 10L to "2G").last().severity)
        assertTrue(radio(0L to "2G").last().cellSummary.contains("does not report: signal, neighbours"))
    }

    @Test
    fun silentMessagesAreFoundOnceHoweverOldTheLineIs() = runBlocking {
        fun hit(time: String) = "$time  100  200 D GsmInboundSmsHandler: Received short message type 0"
        val buffer = mutableListOf(hit("1700000000.100")) + List(5_000) { "1700000001.%03d  1 2 D RILJ: noise $it".format(it % 1000) }
        val lines = buffer.toMutableList()
        val commands = mutableListOf<String>()
        val prefs = context.getSharedPreferences("sms", Context.MODE_PRIVATE)
        val log = SilentSmsLog(prefs) { command ->
            commands += command
            val since = Regex("-T (\\S+)").find(command)?.groupValues?.get(1)?.toBigDecimal()
            val found = lines.filter { "type 0" in it && (since == null || it.substringBefore(' ').toBigDecimal() >= since) }
            (if (found.isEmpty()) 1 else 0) to found.joinToString("\n")
        }
        val counts = mutableListOf<Int>()
        repeat(2) { log.check { counts += it } }
        assertEquals(listOf(1), counts)
        lines += hit("1700000009.500")
        lines += hit("1700000009.500").replace("200 D", "201 D")
        lines.removeAt(0) // The old one scrolled away.
        log.check { counts += it }
        log.check { counts += it }
        assertEquals(listOf(1, 2), counts)
        assertTrue(commands.none { "-t " in it })
        assertTrue(commands.last().contains("-T 1700000009.500"))
        // Not remembered when saving it failed.
        lines += hit("1700000010.000")
        runCatching { log.check { error("disk full") } }
        log.check { counts += it }
        assertEquals(listOf(1, 2, 1), counts)
        assertTrue(runCatching { SilentSmsLog(prefs) { -1 to "Shizuku stopped" }.check { } }.isFailure)
    }

    private val sky = listOf(22.0, 31.5, 38.0, 44.2)
    private val flat = listOf(42.1, 42.3, 42.0, 42.2)
    private val day = FindingSink.DAY_MS

    private fun gnss(name: String) = GnssWatch(GainRange(context.getSharedPreferences(name, Context.MODE_PRIVATE)))

    private fun agc(db: Double, perBand: Boolean = false) = GainReading(listOf(db), perBand)

    /** The receiver wakes for a moment every two minutes, so the readings of one attack are minutes apart. */
    @Test
    fun gpsAttackIsConfirmedAcrossFixes() {
        fun learned(name: String) = gnss(name).also { w -> for (hour in 0..8 * 24) w.feed(sky, agc(-3.0), 1, day + hour * 3_600_000L) }
        val attackAt = 10 * day
        fun GnssWatch.at(fix: Int, cn0: List<Double> = flat) = feed(cn0, agc(-25.0), 1, attackAt + fix * GnssWatch.FIX_INTERVAL_MS).severity

        val watch = learned("sparse")
        assertEquals(
            listOf(SurveillanceSeverity.INFO, SurveillanceSeverity.INFO, SurveillanceSeverity.CRITICAL), (0..2).map { watch.at(it) }
        )
        // A normal sky in between starts the count again, and so does a long time without GPS.
        val mixed = learned("mixed")
        assertTrue((0..8).all { mixed.at(it, if (it % 3 == 2) sky else flat) == SurveillanceSeverity.INFO })
        val rare = learned("rare")
        assertTrue((0..8).all { rare.at(it * 4) == SurveillanceSeverity.INFO })
    }

    @Test
    fun gainComesFromTheNewApiWhereTheChipFillsIt() {
        assertEquals(GainReading(listOf(1.0), true), GainReading.choose(listOf(1.0), listOf(9.0)))
        assertEquals(GainReading(listOf(9.0), false), GainReading.choose(emptyList(), listOf(9.0)))
        // What is normal for one source says nothing about the other.
        val range = GainRange(context.getSharedPreferences("sources", Context.MODE_PRIVATE))
        for (d in 1L..9L) range.isAbnormal(agc(40.0), d * day)
        assertTrue(range.isAbnormal(agc(10.0), 10 * day))
        assertTrue(!range.isAbnormal(agc(10.0, perBand = true), 10 * day))
    }

    @Test
    fun gpsWarnsOnlyWhenTwoSignsLast() {
        val restarts = gnss("restarts")
        val normal = (0 until 200).map { restarts.feed(sky, agc(-14.0), clockCount = it / 10, nowMs = day + it * 5_000L) }
        assertTrue(normal.all { it.severity == SurveillanceSeverity.INFO })

        val watch = gnss("spoof")
        for (hour in 0..8 * 24) watch.feed(sky, agc(-3.0), 1, day + hour * 3_600_000L)
        val attackAt = 10 * day
        val results = (0..8).map { watch.feed(flat, agc(-25.0), 1, attackAt + it * 5_000L).severity }
        assertEquals(List(6) { SurveillanceSeverity.INFO } + List(3) { SurveillanceSeverity.CRITICAL }, results)
        // One sign alone, however long.
        assertTrue((0..100).all { watch.feed(flat, agc(-3.0), 1, attackAt + day + it * 5_000L).severity == SurveillanceSeverity.INFO })
    }

    private val challenge = "fixed-test-challenge".toByteArray()

    private fun chain(name: String): List<X509Certificate> = checkNotNull(javaClass.getResourceAsStream("/attestation/$name.pem")).use { input ->
        CertificateFactory.getInstance("X.509").generateCertificates(input).map { it as X509Certificate }
    }

    @Test
    fun onlyAGoogleSignedHardwareStatementIsVerified() {
        val roots: List<PublicKey> = listOf(chain("locked").last().publicKey)
        fun trust(name: String) = BootAttestation.evaluate(chain(name), challenge, roots).trust
        assertEquals(BootTrust.VERIFIED, trust("locked"))
        assertEquals(BootTrust.FAILED, trust("unlocked"))
        assertEquals(BootTrust.UNKNOWN, trust("custom"))
        assertEquals("written by Android, not by the chip", BootTrust.UNKNOWN, trust("software"))
        assertEquals(BootTrust.UNKNOWN, trust("emulated"))
        assertEquals("a good statement signed with an attested key", BootTrust.FAILED, trust("extended"))

        val good = chain("locked")
        val forged = listOf(good[0], chain("extended")[1], good[2])
        assertEquals(BootTrust.FAILED, BootAttestation.evaluate(forged, challenge, roots).trust)
        assertEquals(BootTrust.FAILED, BootAttestation.evaluate(good, "other".toByteArray(), roots).trust)
        assertEquals(BootTrust.UNKNOWN, BootAttestation.evaluate(emptyList(), challenge, roots).trust)
        val google = BootAttestation.googleRoots(context)
        assertEquals(2, google.size)
        assertEquals(BootTrust.UNKNOWN, BootAttestation.evaluate(good, challenge, google).trust)
        // No hardware key store here, as on a phone that cannot attest.
        assertEquals(BootTrust.UNKNOWN, BootAttestation.check(context).trust)
    }
}
