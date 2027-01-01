package com.omnimonitor.sentinel

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.database.sqlite.SQLiteDatabase
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.FamilyApps
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SentinelWatchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Application = ApplicationProvider.getApplicationContext()
    private val db get() = SentinelDatabase.getInstance(context)
    private var nowMs = 1_800_000_000_000L
    private val hour = 3_600_000L

    @After
    fun tearDown() = SentinelDatabase.replaceWhileClosed { }

    private val challenge = "fixed-test-challenge".toByteArray()
    private val chain: List<X509Certificate> = checkNotNull(javaClass.getResourceAsStream("/attestation/locked.pem")).use { input ->
        CertificateFactory.getInstance("X.509").generateCertificates(input).map { it as X509Certificate }
    }
    private val verified = BootAttestation.evaluate(chain, challenge, listOf(chain.last().publicKey))

    @Test
    fun theChipIsAskedOncePerDayAndAgainAfterARestart() {
        var asked = 0
        var boot = "1"
        var answer = verified
        val check = BootCheck(context.getSharedPreferences("boot", Context.MODE_PRIVATE), { boot }, { nowMs }) { asked++; answer }
        repeat(24) { assertEquals(verified, check.status()); nowMs += hour - 1 }
        assertEquals(1, asked)
        nowMs += hour
        check.status()
        assertEquals(2, asked)
        boot = "2"
        answer = KeyAttestationStatus(BootTrust.FAILED, "unlocked", true, "Orange", false)
        assertEquals(BootTrust.FAILED, check.status().trust)
        assertEquals(answer, check.status())
        assertEquals(3, asked)
        // A key store error is no answer, so the next scan asks again.
        boot = "3"
        answer = KeyAttestationStatus(BootTrust.UNKNOWN, "error", noAnswer = true)
        repeat(2) { check.status() }
        assertEquals(5, asked)
    }

    private var body: String? = null
    private var downloads = 0
    private fun statusList(on: Boolean = true) =
        AttestationStatusList(File(folder.root, "list"), { nowMs }, { on }) { downloads++; body?.let { AttestationStatusList.Download(it, 24 * hour) } }

    private fun revokedList(serial: String, status: String = "REVOKED") = """{"entries":{"$serial":{"status":"$status","reason":"KEY_COMPROMISE"}}}"""

    @Test
    fun aRevokedCertificateAnywhereInTheChainFails() {
        assertEquals(BootTrust.VERIFIED, verified.trust)
        for (certificate in chain) {
            val hex = certificate.serialNumber.toString(16)
            for (written in listOf(hex, hex.uppercase(), "00$hex", certificate.serialNumber.toString(10))) {
                folder.root.listFiles()!!.forEach { it.delete() }
                body = revokedList(written, if (written == hex) "SUSPENDED" else "REVOKED")
                val result = statusList().check(verified)
                assertEquals(written, BootTrust.FAILED, result.trust)
                assertTrue(result.revoked)
            }
        }
        folder.root.listFiles()!!.forEach { it.delete() }
        body = revokedList("abcdef")
        assertEquals(verified, statusList().check(verified))
    }

    @Test
    fun withoutAListTheResultStaysAndSaysSo() {
        val list = statusList()
        fun isOpen(result: KeyAttestationStatus) =
            result.trust == BootTrust.VERIFIED && result.detail.endsWith(AttestationStatusList.NOT_CHECKED)
        assertTrue(isOpen(list.check(verified)))
        list.check(verified)
        assertEquals("waits before it tries again", 1, downloads)
        for (broken in listOf("", "<html>", "{}", """{"entries":{"a":{}}}""")) {
            nowMs += hour
            body = broken
            assertTrue(broken, isOpen(list.check(verified)))
        }
        nowMs += hour
        body = revokedList(chain[1].serialNumber.toString(16))
        assertEquals(BootTrust.FAILED, list.check(verified).trust)
        // The list is too old now and there is no network, but a revoked key does not become good again.
        nowMs += 48 * hour
        body = null
        assertEquals(BootTrust.FAILED, statusList().check(verified).trust)
        val before = downloads
        assertEquals(BootTrust.FAILED, statusList(on = false).check(verified).trust)
        assertEquals(before, downloads)
        // A statement that does not lead to Google has no certificate to look up.
        assertEquals("x", list.check(KeyAttestationStatus(BootTrust.UNKNOWN, "x")).detail)
        assertEquals(600_000L, AttestationStatusList.maxAgeMs("public, max-age=600"))
        assertEquals(24 * hour, AttestationStatusList.maxAgeMs(null))
    }

    private fun installGuard(sameKey: Boolean): String {
        val pkg = "com.omniguard.family"
        val app = ApplicationInfo().apply { packageName = pkg; uid = 10_600; name = "OmniGuard" }
        fun info(name: String, key: String, of: ApplicationInfo?) = PackageInfo().apply {
            packageName = name
            applicationInfo = of
            @Suppress("DEPRECATION")
            signatures = arrayOf(Signature(key))
        }
        shadowOf(context.packageManager).installPackage(info(context.packageName, "aa", context.applicationInfo))
        shadowOf(context.packageManager).installPackage(info(pkg, if (sameKey) "aa" else "bb", app))
        shadowOf(context.getSystemService(DevicePolicyManager::class.java)).setActiveAdmin(ComponentName(pkg, "$pkg.Admin"))
        val info = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply { packageName = pkg; name = "Service"; applicationInfo = app }
        }
        val service = AccessibilityServiceInfo()
        AccessibilityServiceInfo::class.java.getDeclaredField("mResolveInfo").apply { isAccessible = true }.set(service, info)
        shadowOf(context.getSystemService(AccessibilityManager::class.java)).setEnabledAccessibilityServiceList(listOf(service))
        return pkg
    }

    @Test
    fun omniGuardWithOurKeyIsFamilyProtectionAndStaysVisible() {
        val pkg = installGuard(sameKey = true)
        assertTrue(FamilyApps.isOurs(context, pkg))
        val risks = CausalityAndPersistenceAuditor.runAudit(context).risks.filter { it.subject == pkg && it.category != "SIDELOADED_APP" }
        assertEquals(listOf("FAMILY_PROTECTION"), risks.map { it.category })
        assertEquals(SurveillanceSeverity.INFO, risks.single().severity)
        assertTrue(risks.single().detail.contains("Device admin"))
        assertTrue(risks.single().detail.contains("Accessibility"))
    }

    @Test
    fun theSameNameWithAnotherKeyStaysARisk() {
        val pkg = installGuard(sameKey = false)
        assertFalse(FamilyApps.isOurs(context, pkg))
        val categories = CausalityAndPersistenceAuditor.runAudit(context).risks.filter { it.subject == pkg }.map { it.category }
        assertTrue(categories.contains("DEVICE_ADMIN"))
        assertFalse(categories.contains("FAMILY_PROTECTION"))
    }

    @Test
    fun refusedAlertsKeepTheirOwnRow() {
        fun steps(sensors: Boolean, alerts: Boolean) = SetupStep.missing(
            sensors, alerts, usage = true, watchdog = true, battery = true, autostart = true, location = true, backgroundLocation = true
        )
        assertEquals(emptyList<SetupStep>(), steps(sensors = true, alerts = true))
        assertEquals(listOf(SetupStep.ALERTS), steps(sensors = true, alerts = false))
        assertEquals(listOf(SetupStep.SENSORS), steps(sensors = false, alerts = true))
        assertEquals(listOf(SetupStep.SENSORS, SetupStep.ALERTS), steps(sensors = false, alerts = false))

        ShadowEnvironment.addExternalDir("sdcard") // Read by the same permission check.
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.ACCESS_FINE_LOCATION)
        assertFalse(SetupStep.ALERTS in SetupStep.missing(context, watchdog = true))
        assertTrue(SetupStep.BATTERY in SetupStep.missing(context, watchdog = true))
        assertTrue(SetupStep.BACKGROUND_LOCATION in SetupStep.missing(context, watchdog = true))
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        assertTrue(SetupStep.ALERTS in SetupStep.missing(context, watchdog = true))
        assertFalse(SentinelAlerts.post(context, "X", "t", "b"))
    }

    @Test
    fun gpsIsWatchedAfterARestartWhenLocationIsAlwaysAllowed() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val service = Robolectric.buildService(SentinelMonitorService::class.java)
        service.create().startCommand(0, 1)
        assertEquals(GpsWatchState.ACTIVE, SentinelMonitorService.gpsState.value)
        service.destroy()
    }

    @Test
    fun aCaptureStartsOnceAndEndsOnce() {
        val watch = ScreenCaptureWatch()
        assertTrue(watch.update(null, true, 0).isEmpty())
        assertEquals(listOf(ScreenCaptureWatch.Change.Started("com.rec")), watch.update("com.rec", true, 60_000))
        assertTrue(watch.update("com.rec", true, 120_000).isEmpty())
        assertTrue("Shizuku is gone", watch.update(null, false, 180_000).isEmpty())
        assertTrue("and back", watch.update("com.rec", true, 240_000).isEmpty())
        assertEquals(
            listOf(ScreenCaptureWatch.Change.Ended("com.rec", 240_000), ScreenCaptureWatch.Change.Started("com.other")),
            watch.update("com.other", true, 300_000)
        )
    }

    @Test
    fun aScreenCaptureIsOneFindingWithItsEnd() = runBlocking {
        val alerts = mutableListOf<String>()
        val sink = FindingSink(db, { nowMs }) { category, _, _ -> alerts.add(category) }
        val recorder = SensorEventRecorder(context, db, sink, { CallScanResult(CallContext(false), emptyList()) }, ZoneId.of("UTC"))
        val event = SensorActivationEvent(nowMs, "SCREEN_CAPTURE", "com.rec captures the screen", true, "com.rec", SurveillanceSeverity.WARNING, "com.rec")
        repeat(2) { recorder.record(event, true); nowMs += 60_000L } // The second one after a restart of the service.
        recorder.ended(SensorUseEnded("SCREEN_CAPTURE", "com.rec", 5 * 60_000L))
        val finding = db.findingDao().all().single()
        assertEquals("com.rec", finding.subject)
        assertEquals("OPEN", finding.status)
        assertTrue(finding.detail, finding.detail.contains("about 5 min and has stopped"))
        assertEquals(listOf("SCREEN_CAPTURE"), alerts)
    }

    @Test
    fun heldBackAlertsSurviveTheUpgrade() = runBlocking {
        db.openHelper.writableDatabase
        SentinelDatabase.replaceWhileClosed { }
        SQLiteDatabase.openDatabase(context.getDatabasePath(SentinelDatabase.DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.execSQL("DROP TABLE findings")
            old.execSQL("CREATE TABLE `findings` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `subject` TEXT NOT NULL, `fingerprint` TEXT NOT NULL, `severity` TEXT NOT NULL, `title` TEXT NOT NULL, `detail` TEXT NOT NULL, `evidence` TEXT NOT NULL, `signerSha256` TEXT, `firstSeenMs` INTEGER NOT NULL, `lastSeenMs` INTEGER NOT NULL, `occurrences` INTEGER NOT NULL, `status` TEXT NOT NULL, `lastAlertMs` INTEGER, `expectedUntilMs` INTEGER)")
            old.execSQL("CREATE UNIQUE INDEX `index_findings_category_subject_fingerprint` ON `findings` (`category`, `subject`, `fingerprint`)")
            old.execSQL("CREATE INDEX `index_findings_status` ON `findings` (`status`)")
            fun add(subject: String, severity: String, status: String, alerted: String) = old.execSQL(
                "INSERT INTO findings (category, subject, fingerprint, severity, title, detail, evidence, firstSeenMs, lastSeenMs, occurrences, status, lastAlertMs) " +
                    "VALUES ('C', '$subject', '', '$severity', 't', 'd', '', 1, 1, 1, '$status', $alerted)"
            )
            add("due", "CRITICAL", "OPEN", "NULL")
            add("shown", "CRITICAL", "OPEN", "5")
            add("handled", "CRITICAL", "ACKNOWLEDGED", "NULL")
            add("listed", "WARNING", "OPEN", "NULL")
            old.version = 4
        }
        assertEquals(listOf("due"), db.findingDao().alertsDue().map { it.subject })
    }
}
