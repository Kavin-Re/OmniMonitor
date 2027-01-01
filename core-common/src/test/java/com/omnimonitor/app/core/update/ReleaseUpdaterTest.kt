package com.omnimonitor.app.core.update

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.ConnectivityManager
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.omnimonitor.app.core.notifications.AlertChannel
import com.omnimonitor.app.core.update.ReleaseUpdater.Progress
import com.omnimonitor.app.core.update.ReleaseUpdater.UpdateCheckResult
import com.omnimonitor.app.core.update.ReleaseUpdater.UpdateInstallResult
import java.io.File
import java.security.MessageDigest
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNetworkInfo

private val APKS = listOf(
    "app-guard-sharedPhone-release.apk", "app-guard-family-release.apk", "app-release.apk", "app-sentinel-release.apk"
)

private lateinit var current: ReleaseUpdater

private class TestReceiver : UpdateReceiver() {
    override val updater get() = current
}

class TestUpdateWorker(context: Context, params: WorkerParameters) : UpdateWorker(context, params) {
    override val updater get() = TestUpdater
    override val schedule get() = TestSchedule
}

object TestUpdater : ReleaseUpdater(config("app-release.apk"))
object TestSchedule : UpdateWorker.Schedule({ TestUpdater }, TestUpdateWorker::class.java, "test_update")

private fun config(apk: String) = UpdateConfig(
    "Test", apk, "updates_$apk", TestReceiver::class.java, AlertChannel("updates", "Updates", NotificationManager.IMPORTANCE_DEFAULT), 7, { Intent("open") }, "Open Settings"
)

/** What all four apps share. OmniGuard's own tests cover the rest of the way to the install session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReleaseUpdaterTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val pm = context.packageManager
    private val server = MockWebServer()
    private val files = APKS.associateWith { name -> ByteArray(2_000_000) { (it % 200 + name.length).toByte() } }
    private val downloaded = mutableListOf<String>()
    private val seenTags = mutableListOf<String?>()
    private var gone = false
    private val url get() = server.url("/latest").toString()

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val signing = Shadow.newInstanceOf(SigningInfo::class.java).also { shadowOf(it).setSignatures(arrayOf(Signature("aa"))) }
        shadowOf(pm).getInternalMutablePackageInfo(context.packageName).apply { longVersionCode = 1; signingInfo = signing }
        shadowOf(pm).setCanRequestPackageInstalls(true)
        shadowOf(pm).setPackageArchiveInfo(File(context.filesDir, "ota/update.apk").absolutePath, PackageInfo().apply {
            packageName = context.packageName; longVersionCode = 2000; signingInfo = signing
        })
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().trim('/')
                files[path]?.let { downloaded += path; return MockResponse().setBody(Buffer().write(it)) }
                return when (path) {
                    "sums" -> MockResponse().setBody(files.entries.joinToString("\n") { (name, bytes) -> "${hash(bytes)}  $name" })
                    "latest" -> {
                        seenTags += request.getHeader("If-None-Match")
                        when {
                            gone -> MockResponse().setResponseCode(404)
                            request.getHeader("If-None-Match") == "\"one\"" -> MockResponse().setResponseCode(304)
                            else -> MockResponse().setHeader("ETag", "\"one\"").setBody(
                                """{"tag_name":"v9.0.0","body":"versionCode: 2000","assets":[${files.entries.joinToString { (name, bytes) ->
                                    """{"name":"$name","size":${bytes.size},"browser_download_url":"${server.url("/$name")}"}"""
                                }},{"name":"sha256sums.txt","browser_download_url":"${server.url("/sums")}"}]}"""
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun check(updater: ReleaseUpdater) = runBlocking { updater.checkForUpdate(context, url, allowLocalhostHttpForTests = true) }
    private fun background(updater: ReleaseUpdater) = runBlocking { updater.updateInBackground(context, url, allowLocalhostHttpForTests = true) }

    @Suppress("DEPRECATION")
    private fun onMobileData(mobile: Boolean) {
        val type = if (mobile) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI
        val manager = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        manager.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
    }

    private fun notification() = shadowOf(context.getSystemService(NotificationManager::class.java)).getNotification(7)

    @Test
    fun eachAppTakesOnlyItsOwnApk() {
        for (apk in APKS) {
            current = ReleaseUpdater(config(apk))
            val release = (check(current) as UpdateCheckResult.Available).release
            assertEquals(apk, release.apkName)
            assertEquals(hash(files.getValue(apk)), release.expectedSha256)
            assertEquals(2_000_000L, current.status(context).availableBytes)
            assertEquals(UpdateInstallResult.SessionCommitted, runBlocking { current.downloadAndInstall(context, release, true, true) })
        }
        assertEquals(APKS, downloaded)
    }

    @Test
    fun onMobileDataTheWorkerOnlyTellsOnce_andATapStillDownloads() {
        current = ReleaseUpdater(config(APKS[2]))
        onMobileData(true)
        assertFalse(background(current))
        assertTrue(downloaded.isEmpty())
        val text = notification().extras.getCharSequence("android.text").toString()
        assertEquals("It downloads on Wi-Fi. To use mobile data (2 MB), open Settings.", text)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        assertFalse(background(current))
        assertNull("not every day", notification())
        val release = (check(current) as UpdateCheckResult.Available).release
        assertEquals(UpdateInstallResult.SessionCommitted, runBlocking { current.downloadAndInstall(context, release, true, true) })
        // The file is here now, so mobile data is no reason to wait any more.
        assertTrue(background(current))
        assertEquals(1, downloaded.size)
    }

    @Test
    fun onWifiTheWorkerDownloads() {
        current = ReleaseUpdater(config(APKS[3]))
        onMobileData(false)
        assertTrue(background(current))
        assertEquals(listOf(APKS[3]), downloaded)
    }

    @Test
    fun anUnchangedReleaseIsNotSentAgain() {
        current = ReleaseUpdater(config(APKS[2]))
        val first = check(current)
        assertEquals(first, check(current))
        assertEquals(listOf(null, "\"one\""), seenTags)
        gone = true
        assertTrue(check(current) is UpdateCheckResult.UpToDate)
        check(current)
        assertNull("nothing to compare with any more", seenTags.last())
    }

    @Test
    fun aDismissedDialogDoesNotKeepTheCardWaiting() {
        current = ReleaseUpdater(config(APKS[2]))
        onMobileData(false)
        background(current)
        current.setProgress(Progress.WAITING_FOR_USER)
        current.onResume(context)
        assertEquals("the session is still there", Progress.WAITING_FOR_USER, current.progress.value)
        pm.packageInstaller.mySessions.forEach { pm.packageInstaller.abandonSession(it.sessionId) }
        current.onResume(context)
        assertEquals(Progress.IDLE, current.progress.value)
    }

    @Test
    fun theDailyCheckRunsOnAnyNetwork() {
        fun work(name: String) = WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }
        TestSchedule.sync(context)
        assertEquals(NetworkType.CONNECTED, work(TestSchedule.workName).single().constraints.requiredNetworkType)
        TestSchedule.runOnWifi(context)
        assertEquals(NetworkType.UNMETERED, work(TestSchedule.wifiWorkName).single().constraints.requiredNetworkType)
        assertEquals(WorkInfo.State.ENQUEUED, work(TestSchedule.wifiWorkName).single().state)
        TestUpdater.setAutoUpdateEnabled(context, false)
        TestSchedule.sync(context)
        assertTrue(work(TestSchedule.workName).isEmpty() && work(TestSchedule.wifiWorkName).isEmpty())
        val worker = TestListenableWorkerBuilder<TestUpdateWorker>(context).build()
        assertEquals(ListenableWorker.Result.success(), runBlocking { worker.doWork() })
        assertNotNull(TestUpdater.config)
    }
}
