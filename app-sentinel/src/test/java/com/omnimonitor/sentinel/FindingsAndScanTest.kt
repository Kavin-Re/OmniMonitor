package com.omnimonitor.sentinel

import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.telemetry.forensics.ForensicsTools
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.ZoneId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FindingsAndScanTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val db get() = SentinelDatabase.getInstance(context)
    private val day = FindingSink.DAY_MS
    private var nowMs = 1_800_000_000_000L
    private val alerts = mutableListOf<String>()
    private var alertsAllowed = true
    private val sink by lazy {
        FindingSink(db, { nowMs }) { category, _, _ -> alertsAllowed.also { if (it) alerts += category } }
    }

    @After
    fun tearDown() = SentinelDatabase.replaceWhileClosed { }

    private val risk = Finding("USER_CA_CERT", "store", "t", "d", SurveillanceSeverity.CRITICAL, signerSha256 = "A", evidenceSource = "test")
    private fun status() = runBlocking { db.findingDao().all().single().status }

    @Test
    fun aLastingProblemIsStoredAndAlertedOnce() = runBlocking {
        repeat(5) { sink.report(risk); nowMs += day }
        assertEquals(5, db.findingDao().all().single().occurrences)
        assertEquals(listOf("USER_CA_CERT"), alerts)
        assertEquals(1, db.atisEventDao().getRecent().size)

        sink.resolveMissing(setOf("USER_CA_CERT"), emptyList())
        assertEquals("RESOLVED", status())
        sink.report(risk)
        assertEquals("OPEN", status())
        assertEquals(2, alerts.size)
    }

    @Test
    fun anExpectedFindingStaysQuietUntilItExpiresOrTheSignerChanges() = runBlocking {
        sink.report(risk)
        val id = db.findingDao().all().single().id
        sink.markExpected(id)
        nowMs += 89 * day
        sink.report(risk)
        assertEquals("EXPECTED", status())
        sink.report(risk.copy(signerSha256 = "B"))
        assertEquals("OPEN", status())
        sink.markExpected(id)
        nowMs += 91 * day
        sink.report(risk.copy(signerSha256 = "B"))
        assertEquals("OPEN", status())
        assertEquals(3, alerts.size)
    }

    @Test
    fun aRecordingAlertsAgainTheNextDayAndAHeldBackAlertIsNotLost() = runBlocking {
        val recording = risk.copy(category = "MICROPHONE", recurs = true)
        alertsAllowed = false
        sink.report(recording)
        alertsAllowed = true
        repeat(3) { sink.report(recording); nowMs += 60_000L }
        assertEquals(1, alerts.size)
        nowMs += day
        sink.report(recording)
        assertEquals(2, alerts.size)
    }

    @Test
    fun alertsAreLimitedAndQuietAtNight() {
        val t = 5_000_000_000L
        assertEquals(1, (0 until 50).count { SentinelAlerts.allow("LIMIT", t + it * 1_000L) })
        assertEquals(4, (1 until 50).count { SentinelAlerts.allow("LIMIT", t + it * 61_000L) })
        assertTrue(SentinelAlerts.allow("OTHER", t))
        val utc = ZoneId.of("UTC")
        assertTrue(SentinelAlerts.isQuiet(23 * 3_600_000L, utc))
        assertFalse(SentinelAlerts.isQuiet(12 * 3_600_000L, utc))
    }

    private fun recorder(calls: CallScanResult = CallScanResult(CallContext(false), emptyList())) =
        SensorEventRecorder(context, db, sink, { calls }, ZoneId.of("UTC"))

    private fun event(pkg: String?, hour: Int, screenOn: Boolean = true, foreground: String? = pkg, silenced: Boolean = false) =
        SensorActivationEvent(nowMs / day * day + hour * 3_600_000L, "CAMERA", "Camera", screenOn, pkg, SurveillanceSeverity.INFO, foreground, silenced)

    private suspend fun learnedSince(days: Int) =
        db.baselineDao().upsertBaseline(AppBaselineEntity("com.notes", nowMs - days * day, nowMs, 1, "S", "", 1))

    @Test
    fun firstUseAndNewHoursAreUnusual() = runBlocking {
        learnedSince(30)
        val recorder = recorder()
        assertEquals(AtisClassification.UNUSUAL, recorder.record(event("com.notes", 10), true).classification)
        assertTrue(alerts.isEmpty())
        repeat(20) { assertEquals(AtisClassification.EXPECTED_CONSISTENT, recorder.record(event("com.notes", 10), true).classification) }
        assertEquals(AtisClassification.UNUSUAL, recorder.record(event("com.notes", 3), true).classification)
        // At a new hour and not on screen.
        recorder.record(event("com.notes", 4, foreground = "com.other"), true)
        assertEquals(listOf("CAMERA"), alerts)
        val use = db.sensorUseDao().get("com.notes", "CAMERA")!!
        assertEquals(23, use.uses)
        assertEquals(22, use.onScreenUses)
        assertEquals("S", db.findingDao().all().single().signerSha256)
        recorder.ended(SensorUseEnded("CAMERA", "com.notes", 4_000L))
        assertEquals(4_000L, db.sensorUseDao().get("com.notes", "CAMERA")!!.totalDurationMs)
    }

    @Test
    fun learningAndSilencedUseNeverAlert() = runBlocking {
        learnedSince(2)
        recorder().record(event("com.new", 3, foreground = "com.other"), true)
        recorder().record(event("com.hotword", 3, screenOn = false, silenced = true), true)
        assertTrue(alerts.isEmpty())
        assertNull(db.sensorUseDao().get("com.hotword", "CAMERA"))
        recorder().record(event("com.new", 3, screenOn = false), true)
        assertEquals(listOf("CAMERA"), alerts)
    }

    private fun app(signer: String = "A", special: List<String> = emptyList()) =
        AppIdentityRecord("com.app", "App", "1", 1, false, "com.android.vending", signer, emptyList(), special)

    private var apps = listOf(app())
    private var risks = listOf(PersistenceRiskItem("USER_CA_CERT", "store", "cert", SurveillanceSeverity.CRITICAL))
    private var silentSms = 0
    private var auditRuns = 0
    private var boot = KeyAttestationStatus(BootTrust.VERIFIED, "ok")
    private var tamper = emptyList<String>()

    private fun scans(audit: (List<SensorActivationEvent>) -> PersistenceAuditReport = { auditRuns++; PersistenceAuditReport(nowMs, risks, emptyList()) }) =
        ScanRepository(
            db, sink, { apps }, audit, { CallScanResult(CallContext(false), emptyList()) }, {}, { it(emptyList()); emptyList() },
            { onNew -> if (silentSms > 0) onNew(silentSms) }, { boot }, { tamper }, { nowMs }
        )

    @Test
    fun repeatedScansGiveOneFindingAndAChangedSignerIsNeverLost() = runBlocking {
        val scans = scans()
        scans.runScan()
        apps = listOf(app(signer = "B"))
        nowMs += 60_000L
        scans.runScan() // From the open app. The hourly check comes later and sees no difference.
        nowMs += 60_000L
        scans.runScan()
        assertEquals(listOf("SIGNER_CHANGED", "USER_CA_CERT"), db.findingDao().all().map { it.category }.sorted())
        assertEquals(1, db.atisEventDao().getRecent().count { it.eventType == "SIGNER_CHANGED" })
        assertEquals(listOf("USER_CA_CERT", "SIGNER_CHANGED"), alerts)
    }

    @Test
    fun anUnlockedBootloaderAlertsOnceAndAnUnknownAnswerChangesNothing() = runBlocking {
        risks = emptyList()
        val scans = scans()
        suspend fun scan(status: KeyAttestationStatus) { boot = status; nowMs += 3_600_000L; scans.runScan() }
        scan(KeyAttestationStatus(BootTrust.VERIFIED, "ok"))
        scan(KeyAttestationStatus(BootTrust.UNKNOWN, "?"))
        assertTrue(db.findingDao().all().isEmpty())
        val unlocked = KeyAttestationStatus(BootTrust.FAILED, "unlocked", verifiedBootFromTee = "Orange")
        repeat(3) { scan(unlocked) }
        scan(KeyAttestationStatus(BootTrust.UNKNOWN, "?"))
        assertEquals("OPEN", status())
        assertEquals(listOf("BOOT"), alerts)
        scan(KeyAttestationStatus(BootTrust.VERIFIED, "ok"))
        assertEquals("RESOLVED", status())
        tamper = listOf("Frida port", "su found")
        repeat(2) { nowMs += 3_600_000L; scans.runScan() }
        assertEquals(listOf("BOOT", "TAMPER"), alerts)
        tamper = emptyList()
        nowMs += 3_600_000L
        scans.runScan()
        assertTrue(db.findingDao().all().all { it.status == "RESOLVED" })
    }

    @Test
    fun theBannerCountsExactlyTheAlertsThatAreDue() = runBlocking {
        alertsAllowed = false
        sink.report(risk)
        sink.report(risk.copy(subject = "second"))
        sink.report(risk.copy(subject = "only listed", severity = SurveillanceSeverity.WARNING, alert = false))
        suspend fun banner() = db.findingDao().all().count { it.alertDue }
        assertEquals(2, banner())
        sink.acknowledge(db.findingDao().all().first().id)
        assertEquals(1, banner())
        alertsAllowed = true
        sink.alertHeldBack() // The next hourly scan, although the problem is not seen again.
        assertEquals(0, banner())
        assertEquals(1, alerts.size)
    }

    @Test
    fun aFailingStepIsReportedAndDoesNotStopTheRest() = runBlocking {
        silentSms = 1
        val report = scans(audit = { error("no access") }).runScan()
        assertEquals(listOf("app risks"), report.failedSteps)
        assertEquals(listOf("SILENT_SMS"), alerts)
    }

    @Test
    fun scansThatStartTogetherRunOnce() = runBlocking {
        val scans = scans()
        List(3) { async { scans.runScan() } }.awaitAll()
        nowMs += 29_000L
        scans.runScan()
        assertEquals(1, auditRuns)
        scans.runScan(force = true)
        nowMs += 31_000L
        scans.runScan()
        assertEquals(3, auditRuns)
    }

    @Test
    fun anOlderBaselineDoesNotReportAccessItCouldNotSee() {
        val access = app(special = listOf("Overlay"))
        val old = AppBaselineEntity("com.app", 0, 0, 1, "A", "|")
        val (now, first) = AtisBaselineEngine.diffAgainstBaseline(old, access, 1)
        assertTrue(first.isEmpty())
        val later = AtisBaselineEngine.diffAgainstBaseline(now, app(special = listOf("Overlay", "Accessibility")), 2).second
        assertEquals("Newly granted: Accessibility", later.single().detail)
    }

    private fun install(pkg: String, installer: String?, system: Boolean = false, vararg permissions: String) {
        val info = PackageInfo().apply {
            packageName = pkg
            requestedPermissions = arrayOf(*permissions)
            requestedPermissionsFlags = IntArray(permissions.size) { if (permissions[it].endsWith("SYSTEM_ALERT_WINDOW")) 0 else PackageInfo.REQUESTED_PERMISSION_GRANTED }
            applicationInfo = ApplicationInfo().apply { packageName = pkg; uid = 10_500; flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0 }
        }
        shadowOf(context.packageManager).installPackage(info)
        if (installer != null) shadowOf(context.packageManager).setInstallSourceInfo(pkg, installer, installer)
    }

    @Test
    fun hiddenAppsFromAdbAndUnknownStoresAreCritical() {
        val mic = Manifest.permission.RECORD_AUDIO
        install("com.spy.adb", "com.android.shell", false, mic)
        install("com.spy.store", "com.third.store", false, mic)
        install("com.good", "com.android.vending", false, mic)
        val risks = CausalityAndPersistenceAuditor.runAudit(context).risks.filter { it.category == "HIDDEN_ICON_SURVEILLANCE" }
            .associate { it.subject to it.severity }
        assertEquals(SurveillanceSeverity.CRITICAL, risks["com.spy.adb"])
        assertEquals(SurveillanceSeverity.CRITICAL, risks["com.spy.store"])
        assertEquals(SurveillanceSeverity.WARNING, risks["com.good"])
        // A maker's store counts only when it came with the phone.
        install("com.xiaomi.mipicks", null)
        assertFalse(AppSource.isTrusted(context, "com.xiaomi.mipicks"))
        install("com.sec.android.app.samsungapps", null, system = true)
        assertTrue(AppSource.isTrusted(context, "com.sec.android.app.samsungapps"))
    }

    @Test
    fun accessGivenInSettingsIsListed() {
        install("com.overlay", null, false, Manifest.permission.SYSTEM_ALERT_WINDOW)
        val ops = shadowOf(context.getSystemService(AppOpsManager::class.java))
        ops.setMode("android:system_alert_window", 10_500, "com.overlay", AppOpsManager.MODE_DEFAULT) // As on a phone.
        fun access() = AppIdentityInspector.inspectInstalledApps(context).single { it.packageName == "com.overlay" }.specialAccessGrants
        assertEquals(emptyList<String>(), access())
        ops.setMode("android:system_alert_window", 10_500, "com.overlay", AppOpsManager.MODE_ALLOWED)
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", "com.overlay/.Listener")
        assertEquals(listOf("Overlay", "NotificationListener"), access())
    }

    @Test
    fun gpsIsWatchedOnlyAfterAStartFromTheScreen() {
        val service = Robolectric.buildService(SentinelMonitorService::class.java)
        service.create().startCommand(0, 1)
        assertEquals(GpsWatchState.NO_PERMISSION, SentinelMonitorService.gpsState.value)
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        service.startCommand(0, 2)
        assertEquals(GpsWatchState.PAUSED, SentinelMonitorService.gpsState.value)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.get().foregroundServiceType)
        repeat(2) { service.get().onStartCommand(Intent().putExtra("from_screen", true), 0, 3) }
        assertEquals(GpsWatchState.ACTIVE, SentinelMonitorService.gpsState.value)
        assertTrue(service.get().foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION != 0)
        assertEquals(1, shadowOf(context.getSystemService(android.location.LocationManager::class.java)).getLocationUpdateListeners("gps").size)
        service.destroy()
        assertEquals(GpsWatchState.OFF, SentinelMonitorService.gpsState.value)
        assertEquals(3, context.getSystemService(NotificationManager::class.java).notificationChannels.size)
    }

    @Test
    fun oldEvidenceSurvivesTheUpgrade() = runBlocking {
        val file = context.getDatabasePath(SentinelDatabase.DB_NAME).apply { parentFile!!.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            old.execSQL("CREATE TABLE `atis_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `timestampMs` INTEGER NOT NULL, `eventType` TEXT NOT NULL, `packageName` TEXT, `classification` TEXT NOT NULL, `evidenceSource` TEXT NOT NULL, `detail` TEXT NOT NULL, `limitations` TEXT NOT NULL)")
            old.execSQL("INSERT INTO atis_events VALUES (1, 5, 'CAMERA', 'com.app', 'Unusual', 's', 'kept', 'l')")
            old.version = 1
        }
        assertEquals("kept", db.atisEventDao().getRecent().single().detail) // Room checks the whole schema here.
        // Version 3 differs only by the baseline table that version 2 created.
        SentinelDatabase.replaceWhileClosed { }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            for (table in listOf("app_baselines", "sensor_use", "findings")) old.execSQL("DROP TABLE $table")
            old.execSQL("CREATE TABLE `app_baselines` (`packageName` TEXT NOT NULL, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `versionCode` INTEGER NOT NULL, `signerSha256` TEXT, `permFingerprint` TEXT NOT NULL, `knownCameraUser` INTEGER NOT NULL, `knownMicUser` INTEGER NOT NULL, `maxObservedTxBytes` INTEGER NOT NULL, `sampleCount` INTEGER NOT NULL, PRIMARY KEY(`packageName`))")
            old.execSQL("INSERT INTO app_baselines VALUES ('com.app', 1, 2, 3, 'A', 'p|', 1, 1, 9, 7)")
            old.version = 3
        }
        assertEquals(AppBaselineEntity("com.app", 1, 2, 3, "A", "p|", 7), db.baselineDao().getBaseline("com.app"))
    }

    @Test
    fun aBackupIsRestoredAsAWhole() = runBlocking {
        sink.report(risk)
        val file = ByteArrayOutputStream()
        val passphrase = "correct horse".toCharArray()
        SentinelDatabase.backup(context).export(file, passphrase)
        sink.report(risk.copy(subject = "later"))
        SentinelDatabase.backup(context).restore(ByteArrayInputStream(file.toByteArray()), passphrase)
        assertEquals(listOf("store"), db.findingDao().all().map { it.subject })
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun segment(marker: Int, content: ByteArray) =
        bytes(0xFF, marker, (content.size + 2) shr 8, (content.size + 2) and 0xFF) + content

    @Test
    fun onlyThePictureIsLeftOfAPhoto() {
        val start = bytes(0xFF, 0xD8)
        val quant = segment(0xDB, ByteArray(65))
        val icc = segment(0xE2, "ICC_PROFILE".toByteArray() + ByteArray(4))
        val scan = segment(0xDA, ByteArray(10)) + bytes(1, 0xFF, 0x00, 2, 0xFF, 0xD0, 3)
        val end = bytes(0xFF, 0xD9)
        val secrets = listOf(0xE1, 0xED, 0xE2, 0xFE).map { segment(it, "GPS 48.85".toByteArray()) }
        val photo = start + secrets[0] + quant + secrets[1] + icc + secrets[2] + scan + secrets[3] + scan + end + "GPS trailer".toByteArray()
        val clean = ForensicsTools.stripJpegMetadata(photo)
        assertTrue(clean.contentEquals(start + quant + icc + scan + scan + end))
        assertTrue(runCatching { ForensicsTools.stripJpegMetadata("PNG or text".toByteArray()) }.isFailure)
        assertTrue(runCatching { ForensicsTools.stripJpegMetadata(photo.copyOf(150)) }.isFailure)

        val uri = Uri.parse("content://photos/1")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(photo))
        val file = ForensicsTools.stripPhoto(context, uri)
        assertEquals("content", FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).scheme)
        val large = Uri.parse("content://photos/2")
        shadowOf(context.contentResolver).registerInputStream(large, ByteArrayInputStream(photo + ByteArray(26 * 1024 * 1024)))
        assertEquals("The picture is larger than 25 MB.", runCatching { ForensicsTools.stripPhoto(context, large) }.exceptionOrNull()?.message)
    }
}
