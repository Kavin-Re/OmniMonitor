package com.omnimonitor.app.feature.lockout

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.omniguard.app.AppUpdateWorker
import com.omniguard.app.BuildConfig
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.update.ReleaseParser
import com.omnimonitor.app.core.update.ReleaseUpdater.InstallBlocker
import com.omnimonitor.app.core.update.ReleaseUpdater.Signers
import com.omnimonitor.app.core.update.ReleaseUpdater.UpdateCheckResult
import com.omnimonitor.app.core.update.ReleaseUpdater.UpdateInstallResult
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowNetworkInfo
import java.io.File
import java.security.MessageDigest

private const val SHARED = "app-guard-sharedPhone-release.apk"
private const val FAMILY = "app-guard-family-release.apk"
private val HASH_A = "a".repeat(64)
private val HASH_B = "b".repeat(64)

/** What the updater reads from a release. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppUpdateReleaseParsingTest {
    private fun release(vararg names: String, body: String = "versionCode: 1007", extra: String = "") = """
        {"tag_name":"v0.4.0","html_url":"https://example.org/r","body":${org.json.JSONObject.quote(body)}$extra,
         "assets":[${names.joinToString { """{"name":"$it","browser_download_url":"https://example.org/$it"}""" }}]}"""

    private val sums = "$HASH_B  $FAMILY\n$HASH_A  $SHARED\n"

    private fun parse(json: String, shared: Boolean, sums: String = this.sums) =
        ReleaseParser.parseReleaseJson(json, if (shared) SHARED else FAMILY) { sums }

    @Test
    fun eachFlavorGetsItsOwnApk_inAnyOrder() {
        for (names in listOf(listOf(SHARED, FAMILY), listOf(FAMILY, SHARED))) {
            val json = release(*names.toTypedArray(), "sha256sums.txt")
            val shared = parse(json, shared = true)!!
            assertEquals(SHARED to HASH_A, shared.apkName to shared.expectedSha256)
            assertEquals(1007, shared.versionCode)
            val family = parse(json, shared = false)!!
            assertEquals(FAMILY to HASH_B, family.apkName to family.expectedSha256)
        }
    }

    @Test
    fun otherApksAreNeverTaken() {
        assertNull(parse(release(FAMILY, "sha256sums.txt"), shared = true))
        assertNull(parse(release(SHARED, "sha256sums.txt"), shared = false))
        for (name in listOf(
            "app-guard-sharedPhone-release-unsigned.apk", "app-guard-sharedPhone-debug.apk",
            "family-tools-shared.apk", "app-sentinel-shared-release.apk", "$SHARED.idsig"
        )) assertNull(name, parse(release(name, "sha256sums.txt"), true, "$HASH_A  $name"))
    }

    @Test
    fun draftsAndPrereleasesAreIgnored() {
        assertNull(parse(release(SHARED, "sha256sums.txt", extra = ""","draft":true"""), true))
        assertNull(parse(release(SHARED, "sha256sums.txt", extra = ""","prerelease":true"""), true))
    }

    private fun hash(sums: String) = ReleaseParser.resolveExpectedSha256(SHARED, "", "https://x") { sums }

    @Test
    fun checksumFile_isReadLikeSha256sumWritesIt() {
        assertEquals(HASH_A, hash(sums))
        assertEquals("binary mode, CRLF", HASH_A, hash("$HASH_B *$FAMILY\r\n${HASH_A.uppercase()} *$SHARED\r\n"))
        assertNull("another file whose name ends the same", hash("$HASH_A  old-$SHARED"))
        assertNull("too short", hash("${HASH_A.drop(1)}  $SHARED"))
        assertNull("contradiction", hash("$HASH_A  $SHARED\n$HASH_B  $SHARED"))
        assertNull(hash(""))
    }

    @Test
    fun releaseText_countsOnlyWithoutAFile_andOnlyForThisApk() {
        val body = "SHA256: $HASH_B $FAMILY\nSHA256: $HASH_A $SHARED"
        assertEquals(HASH_A, ReleaseParser.resolveExpectedSha256(SHARED, body, null) { error("not called") })
        assertNull(ReleaseParser.resolveExpectedSha256(SHARED, "SHA256: $HASH_B", null) { error("not called") })
        assertNull("the file wins", ReleaseParser.resolveExpectedSha256(SHARED, body, "https://x") { "" })
        assertThrows(IllegalStateException::class.java) {
            ReleaseParser.resolveExpectedSha256(SHARED, body, "https://x") { error("HTTP 503") }
        }
    }

    @Test
    fun versionCode_needsItsOwnLine() {
        assertEquals(1007, ReleaseParser.parseVersionCodeFromBody("OmniGuard release `v1`\r\n\r\nversionCode: 1007\r\n"))
        assertEquals(12, ReleaseParser.parseVersionCodeFromBody("- **versionCode** x\n* versioncode = 12"))
        assertEquals(0, ReleaseParser.parseVersionCodeFromBody("Needs at least versionCode: 900 before"))
        assertEquals("too large", 0, ReleaseParser.parseVersionCodeFromBody("versionCode: 99999999999"))
    }

    private fun newer(code: Int, tag: String, current: Int = 5, name: String = "0.3.0-guard-shared") =
        ReleaseParser.isReleaseNewer(code, tag, current, name)

    @Test
    fun versionCodeDecides_andTheTagOnlyWithoutOne() {
        assertTrue(newer(6, "v0.1.0"))
        assertFalse(newer(5, "v9.0.0"))
        assertFalse(newer(4, "v9.0.0"))
        assertTrue(newer(0, "v0.3.1"))
        assertTrue(newer(0, "v0.10.0"))
        assertTrue(newer(0, "v1.0"))
        assertFalse(newer(0, "v0.3.0"))
        assertFalse(newer(0, "v0.2.99"))
        assertFalse(newer(0, "nightly"))
        assertFalse("no crash on a huge number", newer(0, "v99999999999999.x"))
    }

    @Test
    fun aRotatedKeyIsAccepted_onlyWithTheInstalledKeyInItsLineage() {
        fun single(vararg lineage: String) = Signers(setOf(lineage.last()), lineage.toList())
        val a = single("a")
        assertTrue(a.mayUpdate(a))
        assertTrue("rotated a to b", single("a", "b").mayUpdate(a))
        assertTrue("same current key without its history", single("b").mayUpdate(single("a", "b")))
        assertFalse(single("b").mayUpdate(a))
        assertFalse("back to the old key", a.mayUpdate(single("a", "b")))
        val both = Signers(setOf("a", "b"), emptyList())
        assertTrue(both.mayUpdate(both))
        assertFalse(both.mayUpdate(a))
        assertFalse(a.mayUpdate(both))
        assertFalse(Signers(emptySet(), emptyList()).mayUpdate(Signers(emptySet(), emptyList())))
    }
}

/** Keeps the flags with which the updater reads a file. */
@Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
class RecordingPackageManager : ShadowApplicationPackageManager() {
    @Implementation
    override fun getPackageArchiveInfo(archiveFilePath: String, flags: Int): PackageInfo? {
        archiveFlags = flags
        return super.getPackageArchiveInfo(archiveFilePath, flags)
    }

    companion object {
        var archiveFlags = 0
    }
}

/** From the release on a server to the install session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = android.app.Application::class)
class AppUpdateInstallTest {
    @get:Rule val state = GuardStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pm = context.packageManager
    private val installer = pm.packageInstaller
    private val server = MockWebServer()
    private val apk = ByteArray(100_000) { (it % 251).toByte() }
    private val apkName = AppUpdateManager.config.apkName
    private val staged = File(context.filesDir, "ota/update.apk")
    private var sums = "${sha256(apk)}  $apkName\n"
    private var announced = 2000
    private var downloads = 0
    private var override: (String) -> MockResponse? = { null }
    private val url get() = server.url("/latest").toString()
    private val day = 86_400_000L
    private val now = 1_800_000_000_000L

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun signedBy(vararg keys: String): SigningInfo = Shadow.newInstanceOf(SigningInfo::class.java).also {
        shadowOf(it).setSignatures(arrayOf(Signature(keys.last().toByteArray())))
        if (keys.size > 1) shadowOf(it).setPastSigningCertificates(keys.map { key -> Signature(key.toByteArray()) }.toTypedArray())
    }

    private fun archive(code: Long = 2000, pkg: String = context.packageName, signing: SigningInfo? = signedBy("release")) {
        shadowOf(pm).setPackageArchiveInfo(staged.absolutePath, PackageInfo().apply {
            packageName = pkg
            longVersionCode = code
            signingInfo = signing
        })
    }

    private fun asDeviceOwner() = shadowOf(context.getSystemService(DevicePolicyManager::class.java))
        .setDeviceOwner(SelfProtection.adminComponent(context))

    @Before
    fun setUp() {
        shadowOf(pm).getInternalMutablePackageInfo(context.packageName).apply {
            longVersionCode = 1
            signingInfo = signedBy("release")
        }
        shadowOf(pm).setCanRequestPackageInstalls(true)
        @Suppress("DEPRECATION") // On mobile data the worker waits. That has its own test in core-common.
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(
            ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
        )
        archive()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                override(path)?.let { return it }
                return when (path) {
                    "/latest" -> MockResponse().setBody(
                        """{"tag_name":"v9.0.0","body":"versionCode: $announced","assets":[
                        {"name":"$apkName","browser_download_url":"${server.url("/redirect")}"},
                        {"name":"sha256sums.txt","browser_download_url":"${server.url("/sums")}"}]}"""
                    )
                    "/sums" -> MockResponse().setBody(sums)
                    "/redirect" -> MockResponse().setResponseCode(302).setHeader("Location", "/apk")
                    "/apk" -> MockResponse().setBody(Buffer().write(apk)).also { downloads++ }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun check() = runBlocking { AppUpdateManager.checkForUpdate(context, url, allowLocalhostHttpForTests = true) }

    private fun install(userInitiated: Boolean = true) = runBlocking {
        AppUpdateManager.downloadAndInstall(context, (check() as UpdateCheckResult.Available).release, userInitiated, true)
    }

    private fun background(at: Long = now) = runBlocking { AppUpdateManager.updateInBackground(context, url, at, true) }

    private fun refusal() = (install() as UpdateInstallResult.Failed).reason

    @Test
    fun aGoodRelease_isDownloadedAndCommitted() {
        assertEquals(UpdateInstallResult.SessionCommitted, install())
        val session = installer.mySessions.single()
        assertEquals(context.packageName, session.appPackageName)
        assertTrue(AppUpdateManager.isCurrentSession(context, session.sessionId))
        assertEquals("v9.0.0", AppUpdateManager.lastAvailableTag(context))
        assertNull(AppUpdateManager.lastError(context))
    }

    @Test
    fun aWrongChecksum_neverReachesTheInstaller() {
        sums = "$HASH_A  $apkName\n"
        assertTrue("SHA-256 mismatch" in refusal())
        assertTrue(installer.mySessions.isEmpty())
        assertTrue(File(context.filesDir, "ota").list().orEmpty().isEmpty())
        assertTrue("SHA-256 mismatch" in AppUpdateManager.lastError(context)!!)
    }

    @Test
    fun redirectsToHttp_areRefused() {
        override = { if (it == "/redirect") MockResponse().setResponseCode(302).setHeader("Location", "http://example.org/a.apk") else null }
        assertTrue("Refusing non-HTTPS URL" in refusal())
        assertTrue(installer.mySessions.isEmpty())
    }

    @Test
    fun plainHttpAndEndlessRedirects_areRefused() {
        val plain = runBlocking { AppUpdateManager.checkForUpdate(context, url) }
        assertTrue("Refusing non-HTTPS URL" in (plain as UpdateCheckResult.Error).reason)
        assertEquals(0, server.requestCount)
        override = { MockResponse().setResponseCode(302).setHeader("Location", "/again") }
        assertEquals(UpdateCheckResult.Error("Too many redirects"), check())
        assertEquals(6, server.requestCount)
    }

    @Test
    fun aBrokenOffDownload_isNotInstalled() {
        override = {
            if (it == "/apk") MockResponse().setBody(Buffer().write(apk))
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) else null
        }
        assertTrue(install() is UpdateInstallResult.Failed)
        assertTrue(installer.mySessions.isEmpty())
        background()
        assertTrue("tries again on the next day", AppUpdateManager.isBackgroundDue(context, sha256(apk), now + day))
    }

    @Test
    fun theApkItself_isCheckedAgainstTheInstalledApp() {
        archive(signing = signedBy("stranger"))
        assertEquals("Signing certificate mismatch", refusal())
        archive(signing = null)
        assertEquals("Signing certificate mismatch", refusal())
        archive(pkg = "com.omniguard.other")
        assertEquals("Package mismatch: com.omniguard.other", refusal())
        archive(code = 1)
        assertTrue("the installed version again", "Not newer" in refusal())
        archive(code = 1999)
        assertTrue("the release says 2000", "but the release says 2000" in refusal())
        assertTrue(installer.mySessions.isEmpty())
        assertFalse(staged.exists())
        archive(signing = signedBy("release", "next"))
        assertEquals("a rotated key", UpdateInstallResult.SessionCommitted, install())
    }

    /** The framework of Android 10 and 13 reads no certificates of a file without GET_SIGNATURES. */
    @Test
    @Config(shadows = [RecordingPackageManager::class])
    @Suppress("DEPRECATION")
    fun certificatesOfTheFile_areAskedForInBothWays() {
        assertEquals(UpdateInstallResult.SessionCommitted, install())
        assertEquals(PackageManager.GET_SIGNATURES or PackageManager.GET_SIGNING_CERTIFICATES, RecordingPackageManager.archiveFlags)
    }

    @Test
    fun noReleaseYet_isNotAnError_andAnOutageKeepsWhatIsKnown() {
        check()
        override = { MockResponse().setResponseCode(503) }
        assertTrue(check() is UpdateCheckResult.Error)
        assertEquals("v9.0.0", AppUpdateManager.lastAvailableTag(context))
        assertNotNull(AppUpdateManager.lastError(context))
        override = { MockResponse().setResponseCode(404) }
        assertEquals(UpdateCheckResult.UpToDate(BuildConfig.VERSION_CODE, null), check())
        assertNull(AppUpdateManager.lastError(context))
        assertNull(AppUpdateManager.lastAvailableTag(context))
    }

    @Test
    fun aNewTry_replacesTheOldSession_andUsesTheSameFile() {
        install()
        val first = installer.mySessions.single().sessionId
        install()
        val second = installer.mySessions.single().sessionId
        assertFalse(first == second)
        assertFalse(AppUpdateManager.isCurrentSession(context, first))
        assertEquals(1, downloads)
    }

    @Test
    fun theWorker_offersOneReleaseThreeTimesAtMost_andDownloadsItOnce() {
        for (d in 0..20) {
            background(now + d * day)
            // Without this, the session of the last offer would hide a new one.
            if (d == 1) assertEquals(1, installer.mySessions.size)
        }
        assertEquals(1, downloads)
        assertFalse(AppUpdateManager.isBackgroundDue(context, sha256(apk), now + 100 * day))
        assertTrue("another release", AppUpdateManager.isBackgroundDue(context, HASH_B, now))
    }

    @Test
    fun theWorker_doesNotDownloadARefusedFileAgain() {
        archive(signing = signedBy("stranger"))
        for (d in 0..5) background(now + d * 4 * day)
        assertEquals(1, downloads)
        assertTrue(install() is UpdateInstallResult.Failed)
        assertEquals("the owner may still try", 2, downloads)
    }

    @Test
    fun withoutThePermission_theWorkerAsksInsteadOfDownloading() {
        shadowOf(pm).setCanRequestPackageInstalls(false)
        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java))
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        background()
        assertEquals(0, downloads)
        assertEquals(InstallBlocker.PERMISSION.explanation("OmniGuard"), AppUpdateManager.lastError(context))
        assertNotNull(notifications.getNotification(AppUpdateManager.config.notificationId))
        notifications.notificationManager().cancelAll()
        background(now + day)
        assertNull("no reminder every day", notifications.getNotification(AppUpdateManager.config.notificationId))
        shadowOf(pm).setCanRequestPackageInstalls(true)
        background(now + 2 * day)
        assertEquals("starts as soon as it is allowed", 1, installer.mySessions.size)
    }

    private fun org.robolectric.shadows.ShadowNotificationManager.notificationManager() =
        context.getSystemService(NotificationManager::class.java)

    @Test
    fun deviceOwner_needsNoPermission_andItsHardeningDoesNotBlockUpdates() {
        asDeviceOwner()
        shadowOf(pm).setCanRequestPackageInstalls(false)
        assertTrue(DeviceOwnerEnforcer.applyChildHardening(context, DeviceOwnerTier.FULL_KIOSK_CHILD, true, sharedPhoneOnly = false))
        val set = context.getSystemService(UserManager::class.java).userRestrictions
        assertTrue(set.getBoolean(UserManager.DISALLOW_FACTORY_RESET))
        for (rule in listOf(
            UserManager.DISALLOW_INSTALL_APPS, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY
        )) assertFalse(rule, set.getBoolean(rule))
        assertNull(AppUpdateManager.installBlocker(context))
        background()
        assertEquals(1, installer.mySessions.size)
    }

    @Test
    fun aRuleAgainstInstalling_isNamed_alsoForADeviceOwner() {
        asDeviceOwner()
        shadowOf(context.getSystemService(UserManager::class.java))
            .setUserRestriction(android.os.Process.myUserHandle(), UserManager.DISALLOW_INSTALL_APPS, true)
        assertEquals(InstallBlocker.POLICY, AppUpdateManager.installBlocker(context))
        assertEquals(InstallBlocker.POLICY.explanation("OmniGuard"), refusal())
        assertEquals(0, downloads)
    }

    @Test
    fun switchedOff_theWorkerDoesNothing_andItsScheduleEnds() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().build())
        fun scheduled() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AppUpdateWorker.workName).get()
            .any { it.state == WorkInfo.State.ENQUEUED }
        AppUpdateWorker.sync(context)
        assertTrue(scheduled())
        AppUpdateManager.setAutoUpdateEnabled(context, false)
        AppUpdateWorker.sync(context)
        assertFalse(scheduled())
        background()
        assertEquals(0, server.requestCount)
        AppUpdateManager.setAutoUpdateEnabled(context, true)
        AppUpdateWorker.sync(context)
        assertTrue(scheduled())
    }

    @Test
    fun afterTheUpdate_nothingOfTheOldOfferIsLeft() {
        install(userInitiated = false)
        runBlocking { OtaUpdateManager.onPackageReplacedCleanup(context) }
        assertFalse(staged.exists())
        assertTrue(installer.mySessions.isEmpty())
        assertNull(AppUpdateManager.lastAvailableTag(context))
        assertTrue(AppUpdateManager.isAutoUpdateEnabled(context))
        val events = runBlocking { AppDatabase.getInstance(context).lockDao().getLockEventsBetween(0L, Long.MAX_VALUE) }
        assertTrue(events.any { it.eventType == "OTA_SUCCEEDED" })
    }
}
