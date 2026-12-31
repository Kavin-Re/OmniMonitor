package com.omnimonitor.app.core.monitoring

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.provider.Settings
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import com.omnimonitor.app.core.OmniUiState
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.core.web.RequestReader
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.setupStepIntent
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfTelemetry
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.network.TrafficCounters
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.screentime.ActivityEvent
import com.omnimonitor.app.telemetry.screentime.ActivityEvent.Kind
import com.omnimonitor.app.telemetry.screentime.ScreenTimeTelemetry
import com.omnimonitor.app.telemetry.sensors.SensorReading
import com.omnimonitor.app.telemetry.sensors.SensorRecorder
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MainAppFixesTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val db get() = AppDatabase.getInstance(context)
    private val prefs = DataPlanPreferences(context)
    private val mb = 1024L * 1024L

    @After
    fun tearDown() {
        db.close()
        AppDatabase::class.java.declaredFields.first { it.name == "INSTANCE" }.apply { isAccessible = true }.set(null, null)
    }

    @Test
    fun failuresAddUpAndKeepTheLastSuccess() = runBlocking {
        val ingestion = TelemetryIngestion(context, db)
        ingestion.recordCoverage("GNSS", "OK", "")
        val success = db.sprint0Dao().observeCollectorCoverage().first().single().lastSuccessUtc
        repeat(2) { ingestion.recordCoverage("GNSS", "RESTRICTED", "no access") }
        val row = db.sprint0Dao().observeCollectorCoverage().first().single()
        assertEquals(2, row.failureCount)
        assertEquals(success, row.lastSuccessUtc)
        ingestion.recordCoverage("GNSS", "OK", "")
        assertEquals(0, db.sprint0Dao().observeCollectorCoverage().first().single().failureCount)
    }

    private var tethered: Long? = null
    private fun coordinator() = MonitoringCoordinator(context, prefs, db, { tethered })
    private suspend fun MonitoringCoordinator.hotspot(on: Boolean) = syncHotspotSessionIfChanged(HotspotSnapshot(isApEnabled = on, tetheringBytes24h = tethered))
    private suspend fun hotspots() = db.sampleDao().observeHotspotSessions().first()

    @Test
    fun aHotspotSessionCountsOnlyItsOwnTrafficAlsoAfterTheAppWasKilled() = runBlocking {
        tethered = 100 * mb
        coordinator().hotspot(true)
        tethered = 130 * mb
        val restarted = coordinator()
        restarted.hotspot(true)
        assertNull(hotspots().single().endTimestampUtc)
        restarted.hotspot(false)
        assertEquals(30 * mb, hotspots().single().tetheringBytesDelta)

        // This phone counted nothing yet, then the first bytes.
        tethered = null
        restarted.hotspot(true)
        tethered = 5 * mb
        restarted.hotspot(false)
        assertEquals(5 * mb, hotspots().maxBy { it.id }.tetheringBytesDelta)
        assertTrue(hotspots().all { it.endTimestampUtc != null })
    }

    @Test
    fun aSessionFromBeforeARebootIsClosed() = runBlocking {
        tethered = 1L
        coordinator().hotspot(true)
        db.openHelper.writableDatabase.execSQL("UPDATE hotspot_sessions SET bootId = 'earlier'")
        coordinator().hotspot(true)
        val (old, new) = hotspots().sortedBy { it.id }
        assertEquals("INTERRUPTED", old.stateLabel)
        assertEquals(old.startTimestampUtc, old.endTimestampUtc)
        assertNull(old.tetheringBytesDelta)
        assertNull(new.endTimestampUtc)
    }

    private fun recorder() = TelemetryRecorder(db, TimelineRepository(context, db, prefs), coordinator(), RecipeRunner(context, db, prefs, { emptyMap() }, { true }))
    private fun sample(plugged: Boolean, level: Int, status: String, at: Long = 0L, measured: Boolean = true) = LiveSample(
        takenAtElapsedMs = at,
        network = NetworkSnapshot(speedMeasured = measured),
        battery = BatterySnapshot(levelPercent = level, statusLabel = status, isPlugged = plugged),
        radio = RadioSnapshot(activeTransport = "Cellular")
    )
    private suspend fun charges() = db.sprint0Dao().observeChargeSessions().first()

    @Test
    fun oneChargeIsOneSession() = runBlocking {
        recorder().record(sample(true, 40, "Charging"))
        val reopened = recorder()
        reopened.record(sample(true, 60, "Charging"))
        reopened.record(sample(true, 80, "Not Charging"))
        reopened.record(sample(true, 80, "Charging"))
        assertEquals(1, charges().size)
        reopened.record(sample(false, 79, "Discharging"))
        assertEquals(listOf(40 to 79), charges().map { it.startPercent to it.endPercent })

        reopened.record(sample(true, 50, "Charging"))
        db.openHelper.writableDatabase.execSQL("UPDATE charge_sessions SET bootId = 'earlier' WHERE endTimestampUtc IS NULL")
        recorder().record(sample(false, 70, "Discharging"))
        assertTrue(charges().all { it.endTimestampUtc != null })
    }

    @Test
    fun noSpeedIsStoredRightAfterANetworkChange() = runBlocking {
        recorder().record(sample(false, 50, "Discharging", measured = false))
        assertEquals(0, db.sampleDao().networkBetween(0, Long.MAX_VALUE).size)
    }

    @Test
    fun batteryProtectionAlertsOncePerCharge() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        val coordinator = coordinator()
        fun alerted(level: Int, plugged: Boolean = true): Boolean {
            manager.cancelAll()
            coordinator.checkBatteryHealthAlert(level, plugged)
            return shadowOf(manager).size() > 0
        }
        assertTrue(alerted(80))
        assertEquals(0, (1..20).count { alerted(if (it % 2 == 0) 79 else 80) })
    }

    @Test
    fun speedIsNotComparedBetweenTwoNetworks() {
        var now = 0L
        var counters = TrafficCounters("wlan0", 9_000_000_000, 100)
        val network = NetworkTelemetry(context, { now }, { counters })
        fun next(source: String, rx: Long) = run { now += 1_000; counters = TrafficCounters(source, rx, 100); network.sampleSpeedOnly() }
        assertFalse(network.sampleSpeedOnly().speedMeasured)
        assertEquals(500L, next("wlan0", 9_000_000_500).rxBytesPerSec)
        val switched = next("rmnet0", 90_000_000_000)
        assertFalse(switched.speedMeasured)
        assertEquals(0L, switched.rxBytesPerSec)
        assertEquals(700L, next("rmnet0", 90_000_000_700).rxBytesPerSec)
    }

    private fun use(vararg events: ActivityEvent) =
        ScreenTimeTelemetry.foregroundUse(events.toList(), start = 1_000, end = 2_000).mapValues { it.value.totalMs }

    @Test
    fun screenTimeCountsOnlyWhatLiesInTheWindow() {
        fun event(at: Long, kind: Kind, pkg: String = "a", activity: String = "Main") = ActivityEvent(at, kind, pkg, activity)
        assertEquals(mapOf("a" to 200L), use(event(500, Kind.OPENED), event(1_200, Kind.LEFT)))
        assertEquals("open since before the first event", mapOf("a" to 300L), use(event(1_300, Kind.LEFT)))
        assertEquals("still open", mapOf("a" to 100L), use(event(1_900, Kind.OPENED)))
        assertEquals(emptyMap<String, Long>(), use(event(100, Kind.OPENED), event(900, Kind.LEFT)))
        assertEquals("two pages of one app", mapOf("a" to 300L), use(
            event(1_100, Kind.OPENED), event(1_200, Kind.OPENED, activity = "Second"), event(1_201, Kind.LEFT), event(1_400, Kind.LEFT, activity = "Second"),
            event(1_402, Kind.LEFT)
        ))
        assertEquals("screen off", mapOf("a" to 100L), use(event(1_100, Kind.OPENED), event(1_200, Kind.ALL_LEFT, ""), event(1_800, Kind.LEFT)))
        assertEquals("sudden power off", mapOf("a" to 100L, "b" to 50L), use(
            event(1_100, Kind.OPENED), event(1_200, Kind.LEFT), event(1_200, Kind.OPENED, "b"), event(1_250, Kind.OPENED, "b", "Second"),
            event(1_900, Kind.RESTARTED, "")
        ))
    }

    @Test
    fun appsNobodyOpenedAreListedAsUnused() {
        shadowOf(context.getSystemService(android.app.AppOpsManager::class.java))
            .setMode(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, android.app.AppOpsManager.MODE_ALLOWED)
        val now = System.currentTimeMillis()
        val pm = shadowOf(context.packageManager)
        fun install(pkg: String, daysAgo: Int) {
            pm.installPackage(android.content.pm.PackageInfo().apply {
                packageName = pkg
                firstInstallTime = now - daysAgo * 86_400_000L
                applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = pkg; name = pkg }
            })
            val main = android.content.ComponentName(pkg, "$pkg.Main")
            pm.addActivityIfNotPresent(main)
            pm.addIntentFilterForActivity(main, android.content.IntentFilter(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            })
        }
        install("never.opened", 90)
        install("used.today", 90)
        install("just.installed", 2)
        val usage = shadowOf(context.getSystemService(android.app.usage.UsageStatsManager::class.java))
        for (interval in 0..4) usage.addUsageStats(
            interval,
            org.robolectric.shadows.ShadowUsageStatsManager.UsageStatsBuilder.newBuilder().setPackageName("used.today")
                .setFirstTimeStamp(now - 1_000_000).setLastTimeStamp(now - 1_000).setLastTimeUsed(now - 1_000).build()
        )
        assertEquals(listOf("never.opened"), ScreenTimeTelemetry(context).collectLast24Hours().unusedApps30d.map { it.packageName })
    }

    @Test
    fun satellitesAreWatchedOnceLocationIsAllowed() = runBlocking {
        val locations = context.getSystemService(android.location.LocationManager::class.java)
        fun watchers() = org.robolectric.util.ReflectionHelpers.getField<List<*>>(shadowOf(locations), "gnssStatusTransports").size
        val watch = MutableStateFlow(false)
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            com.omnimonitor.app.telemetry.gnss.GnssTelemetry(context).observeSatellitesWhile(watch).collect {}
        }
        suspend fun settle() = repeat(20) { kotlinx.coroutines.yield() }
        settle()
        assertEquals(0, watchers())
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        watch.value = true
        settle()
        assertEquals(1, watchers())
        // The status callback alone does not switch a real receiver on.
        fun gpsRequests() = shadowOf(locations).getLocationRequests(android.location.LocationManager.GPS_PROVIDER).size
        assertEquals(1, gpsRequests())
        watch.value = false
        settle()
        assertEquals(0, watchers())
        assertEquals(0, gpsRequests())
        job.cancel()
    }

    @Test
    fun aBluetoothScanStopsByItselfAndReportsProblems() {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        shadowOf(adapter).setEnabled(true)
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        val bluetooth = BluetoothRfTelemetry(context)
        fun scanning() = bluetooth.sample().isScanningBle

        bluetooth.toggleBleScan()
        assertTrue(scanning())
        assertEquals(1, scanner.scanCallbacks.size)
        ShadowLooper.idleMainLooper(BluetoothRfTelemetry.SCAN_LIMIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(scanning())
        assertEquals(0, scanner.scanCallbacks.size)

        bluetooth.toggleBleScan()
        scanner.scanCallbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertFalse(scanning())
        assertEquals("The scan failed (code 3).", bluetooth.sample().scanNote)

        bluetooth.toggleBleScan()
        shadowOf(adapter).setEnabled(false)
        assertFalse(scanning())
        shadowOf(adapter).setEnabled(true)
        bluetooth.toggleBleScan()
        assertTrue("the next tap starts a scan", scanning())
        bluetooth.stopBleScan()
        assertFalse(scanning())
    }

    private fun <T> withServer(block: (Int, String) -> T): T {
        val port = ServerSocket(0).use { it.localPort }
        val server = WebCompanionServer({ OmniUiState() })
        val token = server.start(port = port).ephemeralToken
        return try { block(port, token) } finally { server.stop() }
    }

    private fun Socket.answer() = getInputStream().bufferedReader().readLine().orEmpty()

    @Test
    fun theWebCompanionBoundsWhatAStrangerCanSend() = withServer { port, token ->
        fun connect() = Socket(InetAddress.getByName("127.0.0.1"), port).apply { soTimeout = 15_000 }
        connect().use { socket ->
            val block = ByteArray(64 * 1024) { 'a'.code.toByte() }
            repeat(160) { socket.getOutputStream().write(block) }
            assertTrue(socket.answer().contains("431"))
        }
        connect().use { socket ->
            socket.getOutputStream().write("POST /api/lockout/x HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\n\r\n".toByteArray())
            assertTrue(socket.answer().contains("501"))
        }
    }

    /** With its own server: a finished request may hold its place for a moment longer than its connection. */
    @Test
    fun theWebCompanionBoundsHowManyStrangersConnect() = withServer { port, _ ->
        fun connect() = Socket(InetAddress.getByName("127.0.0.1"), port).apply { soTimeout = 15_000 }
        val idle = List(WebCompanionServer.MAX_CLIENTS) { connect() }
        connect().use { assertTrue(it.answer().contains("503")) }
        idle.forEach { it.close() }
    }

    @Test
    fun aRequestIsReadWithinItsLimits() {
        val endless = object : InputStream() {
            var given = 0L
            override fun read(): Int { given++; return 'a'.code }
        }
        assertThrows(RequestReader.TooLarge::class.java) { RequestReader(endless).readLine() }
        assertTrue(endless.given < 64 * 1024)
        val manyLines = RequestReader("x: y\r\n".repeat(10_000).byteInputStream())
        assertThrows(RequestReader.TooLarge::class.java) { while (true) manyLines.readLine() }
        var now = 0L
        val slow = RequestReader(endless) { now += 5_000; now }
        assertThrows(java.io.InterruptedIOException::class.java) { slow.readLine() }
    }

    @Test
    fun eachSetupStepOpensThePageWhereItCanBeGranted() {
        fun action(step: String) = setupStepIntent(step, "pkg")?.action
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, action("UsageStats & UsageEvents"))
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, action("Notification Listener"))
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, action("Post Notifications"))
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, action("Fine Location"))
        assertNull(action("Shizuku"))
    }

    @Test
    fun aLongSensorRecordingGoesToAFileWithALimit() {
        val file = java.io.File(context.cacheDir, "s.csv")
        val reading = listOf(SensorReading(1, "=Light", "v", 0f, "1.00"))
        val recorder = SensorRecorder(file)
        recorder.start()
        repeat(100_000) { assertTrue(recorder.add(it.toLong(), reading)) }
        recorder.stop()
        assertEquals(100_000, recorder.rows)
        val csv = ByteArrayOutputStream().also(recorder::copyTo).toString().lines()
        assertEquals(100_002, csv.size)
        assertFalse(csv[1].contains(",=Light"))
        val small = SensorRecorder(file, maxBytes = 100)
        small.start()
        assertTrue((0..10).any { !small.add(1, reading) })
        small.stop()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun theTileShowsWhetherMonitoringRuns() {
        val running = LiveMonitorService::class.java.getDeclaredField("_isRunning").apply { isAccessible = true }
            .get(null) as MutableStateFlow<Boolean>
        val tile = Robolectric.setupService(LiveMonitorTileService::class.java)
        try {
            tile.onStartListening()
            assertEquals(Tile.STATE_INACTIVE, tile.qsTile.state)
            running.value = true
            ShadowLooper.idleMainLooper()
            assertEquals(Tile.STATE_ACTIVE, tile.qsTile.state)
        } finally {
            running.value = false
            tile.onStopListening()
        }
    }
}
