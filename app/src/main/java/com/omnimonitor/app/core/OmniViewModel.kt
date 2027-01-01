package com.omnimonitor.app.core

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BatterySampleEntity
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.CollectorCoverageEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.database.entity.IntelligenceInsightEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.TimelineNoteEntity
import com.omnimonitor.app.core.datastore.DataPlanPreferences
import com.omnimonitor.app.core.datastore.DataPlanSettings
import com.omnimonitor.app.core.datastore.OmniThemeMode
import com.omnimonitor.app.core.diagnostics.ApiCapabilityChecker
import com.omnimonitor.app.core.diagnostics.ApiDiagnosticItem
import com.omnimonitor.app.core.intelligence.IntelligenceEngine
import com.omnimonitor.app.core.monitoring.FailureDetection
import com.omnimonitor.app.core.monitoring.HotspotSnapshot
import com.omnimonitor.app.core.monitoring.LiveMonitorService
import com.omnimonitor.app.core.monitoring.LiveSample
import com.omnimonitor.app.core.monitoring.PlanUsage
import com.omnimonitor.app.core.monitoring.TelemetryHub
import com.omnimonitor.app.core.monitoring.MonitorRuntime
import com.omnimonitor.app.core.monitoring.PackageInventoryRepository
import com.omnimonitor.app.core.monitoring.TelemetryIngestion
import com.omnimonitor.app.core.monitoring.TelemetryWorker
import com.omnimonitor.app.core.permissions.CapabilityManager
import com.omnimonitor.app.core.shizuku.ShizukuBridge
import com.omnimonitor.app.core.shizuku.ShizukuStatus
import com.omnimonitor.app.core.timeline.BetweenWindowSummary
import com.omnimonitor.app.core.timeline.TimeUtils
import com.omnimonitor.app.core.timeline.TimelineEvent
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.core.web.WebCompanionState
import com.omnimonitor.app.telemetry.battery.BatteryAnalytics
import com.omnimonitor.app.telemetry.battery.BatteryAnalyticsSnapshot
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfSnapshot
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfTelemetry
import com.omnimonitor.app.telemetry.cpuram.CpuRamSnapshot
import com.omnimonitor.app.telemetry.firewall.FirewallState
import com.omnimonitor.app.telemetry.firewall.LocalFirewallVpnService
import com.omnimonitor.app.telemetry.forensics.DeepSleepSnapshot
import com.omnimonitor.app.telemetry.forensics.ElfAlignmentReport
import com.omnimonitor.app.telemetry.forensics.ExitReasonEntry
import com.omnimonitor.app.telemetry.gnss.GnssSnapshot
import com.omnimonitor.app.telemetry.gnss.GnssTelemetry
import com.omnimonitor.app.telemetry.hardware.HardwareSnapshot
import com.omnimonitor.app.telemetry.hardware.HardwareTelemetry
import com.omnimonitor.app.telemetry.logs.LogEntry
import com.omnimonitor.app.telemetry.logs.SystemLogReader
import com.omnimonitor.app.telemetry.network.NetworkSnapshot
import com.omnimonitor.app.telemetry.notifications.NotificationEvent
import com.omnimonitor.app.core.monitoring.MonitoringCoordinator
import com.omnimonitor.app.telemetry.notifications.NotificationHistoryStore
import com.omnimonitor.app.telemetry.privacy.AppPrivacyReport
import com.omnimonitor.app.telemetry.privacy.PrivacyAuditor
import com.omnimonitor.app.telemetry.radio.LinkAndInterfaceSnapshot
import com.omnimonitor.app.telemetry.radio.NetworkDeepTools
import com.omnimonitor.app.telemetry.radio.RadioSnapshot
import com.omnimonitor.app.telemetry.radio.RadioTelemetry
import com.omnimonitor.app.telemetry.radio.RawDnsResult
import com.omnimonitor.app.telemetry.radio.TlsCertReport
import com.omnimonitor.app.telemetry.screentime.ScreenTimeSnapshot
import com.omnimonitor.app.telemetry.screentime.ScreenTimeTelemetry
import com.omnimonitor.app.telemetry.sensors.SensorReading
import com.omnimonitor.app.telemetry.sensors.SensorTelemetry
import com.omnimonitor.app.telemetry.sensors.SensorUtilitiesSnapshot
import com.omnimonitor.app.telemetry.storage.StorageCleaner
import com.omnimonitor.app.telemetry.storage.StorageCleanerReport
import com.omnimonitor.app.telemetry.storage.StorageSnapshot
import com.omnimonitor.app.telemetry.storage.StorageTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OmniUiState(
    val capabilities: CapabilityStatus = CapabilityStatus(false, false, false, false, false, false),
    val isLiveServiceRunning: Boolean = false,
    val shizukuStatus: ShizukuStatus = ShizukuStatus(),
    val apiDiagnostics: List<ApiDiagnosticItem> = emptyList(),
    val activeFailures: List<FailureDetection> = emptyList(),
    val coverageLedger: List<CoverageLedgerEntity> = emptyList(),
    val bootSessions: List<BootSessionEntity> = emptyList(),
    val intelligenceInsights: List<IntelligenceInsightEntity> = emptyList(),
    val healthScore: Int = 100,
    val dataPlanSettings: DataPlanSettings = DataPlanSettings(),
    val hotspot: HotspotSnapshot = HotspotSnapshot(),
    val hotspotSessions: List<HotspotSessionEntity> = emptyList(),
    val timelineSummary: BetweenWindowSummary = BetweenWindowSummary(0L, 0L),
    val network: NetworkSnapshot = NetworkSnapshot(),
    val planUsage: PlanUsage? = null,
    val screenTime: ScreenTimeSnapshot = ScreenTimeSnapshot(),
    val storage: StorageSnapshot = StorageSnapshot(),
    val storageCleaner: StorageCleanerReport = StorageCleanerReport(),
    val cpuRam: CpuRamSnapshot = CpuRamSnapshot(),
    val battery: BatterySnapshot = BatterySnapshot(),
    val batteryAnalytics: BatteryAnalyticsSnapshot = BatteryAnalyticsSnapshot(),
    val batteryHistoryLevels: List<Float> = emptyList(),
    val networkSpeedHistoryKb: List<Float> = emptyList(),
    val ramUsageHistoryPercent: List<Float> = emptyList(),
    val privacyReports: List<AppPrivacyReport> = emptyList(),
    val firewall: FirewallState = FirewallState(),
    val notifications: List<NotificationEvent> = emptyList(),
    val persistedNotifications: List<NotificationRecordEntity> = emptyList(),
    val radio: RadioSnapshot = RadioSnapshot(),
    val linkAndInterfaces: LinkAndInterfaceSnapshot = LinkAndInterfaceSnapshot(),
    val rawDnsResult: RawDnsResult? = null,
    val tlsCertReport: TlsCertReport? = null,
    val logs: List<LogEntry> = emptyList(),
    val sensors: List<SensorReading> = emptyList(),
    val sensorUtilities: SensorUtilitiesSnapshot = SensorUtilitiesSnapshot(),
    val hardware: HardwareSnapshot = HardwareSnapshot(),
    val bluetoothRf: BluetoothRfSnapshot = BluetoothRfSnapshot(),
    val gnss: GnssSnapshot = GnssSnapshot(),
    val cameraStatus: String = "All cameras idle",
    val micStatus: String = "Mic idle",
    val deepSleep: DeepSleepSnapshot = DeepSleepSnapshot(),
    val exitReasons: List<ExitReasonEntry> = emptyList(),
    val elfReport: ElfAlignmentReport? = null,
    val webCompanion: WebCompanionState = WebCompanionState(),
    val dailyMobileUse: com.omnimonitor.app.feature.dataplan.DailyMobileUse? = null,
    val chargePhase: com.omnimonitor.app.telemetry.battery.ChargePhase = com.omnimonitor.app.telemetry.battery.ChargePhase.DISCHARGING,
    val wakeCoincidencesCount: Int = 0
) {
    /** What counts against the data plan. The last 24 hours stand in until the cycle has been measured. */
    val planMobileBytes: Long get() = planUsage?.mobileBytes ?: network.mobileBytes24h

    val dataForecast: com.omnimonitor.app.feature.dataplan.DataPlanForecast?
        get() = com.omnimonitor.app.feature.dataplan.DataPlanBurnRate.forecast(dailyMobileUse, planUsage, dataPlanSettings.mobileQuotaMb)
}

class OmniViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val db = AppDatabase.getInstance(context)
    private val prefs = DataPlanPreferences(context)
    private val timelineRepo = TimelineRepository(context, db, prefs)
    private val hub = TelemetryHub.get(context)
    private val capabilityManager = CapabilityManager(
        context = context,
        diagnosticsProvider = { com.omnimonitor.app.core.diagnostics.ApiCapabilityChecker.runDiagnostics(it) },
        snapshotStore = com.omnimonitor.app.core.permissions.CapabilitySnapshotStore { ts, name, state, detail ->
            db.sprint0Dao().insertCapabilitySnapshot(
                com.omnimonitor.app.core.database.entity.CapabilitySnapshotEntity(
                    timestampUtc = ts,
                    capabilityName = name,
                    state = state,
                    detail = detail
                )
            )
        }
    )
    private val monitorRuntime = MonitorRuntime(context)
    private val telemetryIngestion = TelemetryIngestion(context, db)
    private val packageInventoryRepo = PackageInventoryRepository(context)
    private val webCompanionServer = WebCompanionServer(
        stateProvider = { _uiState.value },
        peersProvider = {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                runCatching { db.meshDao().getAllPeers() }.getOrDefault(emptyList())
            }
        }
    )

    private val screenTimeTelemetry = ScreenTimeTelemetry(context)
    private val storageTelemetry = StorageTelemetry(context)
    private val radioTelemetry = RadioTelemetry(context)
    private val logReader = SystemLogReader()
    private val sensorTelemetry = SensorTelemetry(context)
    private val hardwareTelemetry = HardwareTelemetry(context)
    private val bluetoothRfTelemetry: BluetoothRfTelemetry = BluetoothRfTelemetry(context) { showBluetooth() }

    private fun showBluetooth() = _uiState.update { it.copy(bluetoothRf = bluetoothRfTelemetry.sample()) }
    private val gnssTelemetry = GnssTelemetry(context)
    private val coordinator = MonitoringCoordinator(context, prefs, db)
    private val locationAllowed = MutableStateFlow(com.omnimonitor.app.core.permissions.PermissionStep.LOCATION.isGranted(context))
    private val webCompanionRuns = MutableStateFlow(false)

    private val _uiState = MutableStateFlow(
        OmniUiState(
            dataPlanSettings = DataPlanSettings(
                appExperienceMode = DataPlanPreferences.getAppExperienceModeSync(context),
                onboardingCompleted = DataPlanPreferences.isOnboardingCompletedSync(context)
            )
        )
    )
    val uiState: StateFlow<OmniUiState> = _uiState.asStateFlow()

    /** Only the GNSS page collects this. The receiver stops five seconds after the page is left. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val gnss: StateFlow<GnssSnapshot> = locationAllowed.flatMapLatest { gnssTelemetry.observe() }
        .onEach { now -> _uiState.update { it.copy(gnss = now) } }
        .onCompletion { _uiState.update { it.copy(gnss = it.gnss.copy(satellites = emptyList())) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GnssSnapshot())

    private var selectedTimelineHours = 6
    private var batteryRows: List<BatterySampleEntity> = emptyList()
    private var batteryCurveAt = -15_000L

    init {
        TelemetryWorker.schedule(context)
        com.omnimonitor.app.core.update.AppUpdateWorker.sync(context)
        startLiveTelemetry()
        refreshHeavyCollectors()
        observeFlows()
    }

    fun selectTimelineWindow(hours: Int) {
        selectedTimelineHours = hours
        viewModelScope.launch(Dispatchers.IO) {
            val end = TimeUtils.nowUtcMs()
            val start = end - hours * 60L * 60L * 1000L
            showTimeline(timelineRepo.queryBetween(start, end))
        }
    }

    fun selectCustomTimelineRange(startUtc: Long, endUtc: Long) {
        val safeStart = minOf(startUtc, endUtc)
        val safeEnd = maxOf(startUtc, endUtc)
        viewModelScope.launch(Dispatchers.IO) {
            showTimeline(timelineRepo.queryBetween(safeStart, safeEnd))
        }
    }

    private val _timelineHasMore = MutableStateFlow(true)
    val timelineHasMore: StateFlow<Boolean> = _timelineHasMore.asStateFlow()

    /** Adds the next page to the event feed. */
    fun loadOlderTimeline() {
        val summary = _uiState.value.timelineSummary
        val last = summary.events.lastOrNull() ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val page = timelineRepo.olderEvents(summary.startUtc, last.timestampUtc, last.id, TIMELINE_PAGE)
            _timelineHasMore.value = page.size == TIMELINE_PAGE
            _uiState.update {
                val shown = it.timelineSummary
                if (shown.events.lastOrNull()?.id != last.id) it else it.copy(timelineSummary = shown.copy(events = shown.events + page))
            }
        }
    }

    /** The whole window, not only the pages on screen. For exports. */
    suspend fun allTimelineEvents(): List<TimelineEvent> {
        val window = _uiState.value.timelineSummary
        return timelineRepo.olderEvents(window.startUtc, window.endUtc + 1, 0L, limit = 100_000)
    }

    private fun showTimeline(summary: BetweenWindowSummary) {
        _timelineHasMore.value = summary.events.size >= FIRST_TIMELINE_PAGE
        _uiState.update { it.copy(timelineSummary = summary) }
    }

    fun saveDataPlan(
        mobileQuotaMb: Long,
        wifiQuotaMb: Long,
        billingCycleDay: Int,
        warnAt80: Boolean,
        warnAt100: Boolean
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.updateDataPlan(mobileQuotaMb, wifiQuotaMb, billingCycleDay, warnAt80, warnAt100)
            refreshDailyUse()
        }
    }

    private fun refreshDailyUse() {
        val daily = coordinator.queryDailyMobileUse()
        _uiState.update { it.copy(dailyMobileUse = daily) }
    }

    fun setStoreNotificationTitles(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val currentDays = _uiState.value.dataPlanSettings.notificationRetentionDays
            prefs.setNotificationPrivacy(enabled, currentDays)
        }
    }

    fun addTimelineNote(text: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val now = TimeUtils.nowUtcMs()
            val elapsed = TimeUtils.elapsedMs()
            val boot = TimeUtils.bootId()
            db.sprint0Dao().insertTimelineNote(TimelineNoteEntity(timestampUtc = now, noteText = text))
            db.timelineDao().insertDeviceEvent(
                DeviceEventEntity(
                    timestampUtc = now,
                    elapsedRealtimeMs = elapsed,
                    bootId = boot,
                    eventType = "NOTE",
                    source = "User",
                    sourceEventKey = "note_${boot}_$elapsed",
                    confidence = 1.0f,
                    summary = "Note: $text"
                )
            )
            selectTimelineWindow(selectedTimelineHours)
        }
    }

    fun togglePinnedRoute(route: String) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.togglePinnedRoute(route)
        }
    }

    fun setThemeMode(mode: OmniThemeMode) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setThemeMode(mode)
        }
    }

    fun setAppExperienceMode(mode: com.omnimonitor.app.core.datastore.AppExperienceMode) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setAppExperienceMode(mode)
        }
    }

    fun setOnboardingCompleted(completed: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setOnboardingCompleted(completed)
        }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            prefs.setUseDynamicColor(enabled)
        }
    }

    fun runInternetHealthCheck() {
        viewModelScope.launch(Dispatchers.IO) {
            val health = radioTelemetry.runInternetHealthCheck()
            val linkInfo = NetworkDeepTools.inspectLinkAndInterfaces(context)
            _uiState.update { state ->
                state.copy(
                    radio = state.radio.copy(internetHealth = health),
                    linkAndInterfaces = linkInfo
                )
            }
        }
    }

    fun runRawDnsQuery(domain: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = NetworkDeepTools.queryRawDns(domain)
            _uiState.update { it.copy(rawDnsResult = res) }
        }
    }

    fun inspectTlsCertificate(host: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cert = NetworkDeepTools.inspectTlsCertificate(host)
            _uiState.update { it.copy(tlsCertReport = cert) }
        }
    }

    fun toggleBleScan() = bluetoothRfTelemetry.toggleBleScan()

    fun stopBleScan() = bluetoothRfTelemetry.stopBleScan()

    fun toggleWebCompanion(allowTailscale: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val next = if (_uiState.value.webCompanion.isRunning) {
                webCompanionServer.stop()
            } else {
                webCompanionServer.start(allowTailscale = allowTailscale)
            }
            webCompanionRuns.value = next.isRunning
            hub.watchedRemotely.value = next.isRunning
            _uiState.update { it.copy(webCompanion = next) }
        }
    }

    private var sensorJob: kotlinx.coroutines.Job? = null

    fun setSensorsActive(active: Boolean) {
        if (active) {
            if (sensorJob?.isActive == true) return
            sensorJob = viewModelScope.launch {
                val sm = context.getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
                val totalCount = sm.getSensorList(android.hardware.Sensor.TYPE_ALL).size
                sensorTelemetry.observeSensors().collect { readings ->
                    val utils = SensorTelemetry.computeUtilities(readings, totalCount)
                    _uiState.update { it.copy(sensors = readings, sensorUtilities = utils) }
                }
            }
        } else {
            sensorJob?.cancel()
            sensorJob = null
        }
    }

    override fun onCleared() {
        sensorJob?.cancel()
        bluetoothRfTelemetry.stopBleScan()
        webCompanionServer.stop()
        hub.watchedRemotely.value = false
        super.onCleared()
    }

    fun loadSystemLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            val logs = logReader.readRecent(limit = 150)
            _uiState.update { it.copy(logs = logs) }
        }
    }

    fun scanStorageCleaner() {
        viewModelScope.launch(Dispatchers.IO) {
            val report = StorageCleaner.scanAccessibleStorage()
            _uiState.update { it.copy(storageCleaner = report) }
        }
    }

    /** After a visit to Android's settings. Measures nothing, so it can run whenever the app comes back. */
    fun refreshCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            val before = _uiState.value.capabilities
            val caps = PermissionChecker.inspect(context)
            locationAllowed.value = caps.hasLocation
            // The pages are empty without it, so they are filled as soon as it is there.
            if (caps.hasUsageStats && !before.hasUsageStats && _uiState.value.apiDiagnostics.isNotEmpty()) return@launch refreshHeavyCollectors()
            val diagnostics = capabilityManager.evaluateAndRecordTransitions()
            _uiState.update { it.copy(capabilities = caps, apiDiagnostics = diagnostics, activeFailures = failures(diagnostics)) }
        }
    }

    private fun failures(diagnostics: List<ApiDiagnosticItem>) = monitorRuntime.runFailureDetectors(
        diagnostics = diagnostics,
        vpnShouldBeActive = _uiState.value.firewall.blockedPackages.isNotEmpty(),
        vpnActuallyActive = _uiState.value.firewall.isActive,
        dbError = null
    )

    fun refreshHeavyCollectors() {
        viewModelScope.launch(Dispatchers.IO) {
            telemetryIngestion.recordBootSessionIfNeeded()
            val caps = PermissionChecker.inspect(context)
            val shizuku = ShizukuBridge.inspect(context)
            val diagnostics = capabilityManager.evaluateAndRecordTransitions()
            val failures = failures(diagnostics)
            val screenTime = screenTimeTelemetry.collectLast24Hours()
            val hardware = hardwareTelemetry.collect()
            val bluetoothRf = bluetoothRfTelemetry.sample()
            val gnss = gnssTelemetry.sample(_uiState.value.gnss.satellites)
            val linkInfo = NetworkDeepTools.inspectLinkAndInterfaces(context)
            val elapsed = android.os.SystemClock.elapsedRealtime()
            val uptime = android.os.SystemClock.uptimeMillis()
            val dsMs = (elapsed - uptime).coerceAtLeast(0L)
            val deepSleep = DeepSleepSnapshot(
                elapsedRealtimeMs = elapsed,
                uptimeMs = uptime,
                deepSleepMs = dsMs,
                deepSleepPercent = if (elapsed > 0L) (dsMs.toFloat() / elapsed) * 100f else 0f
            )
            val exits = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                runCatching {
                    val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    am.getHistoricalProcessExitReasons(null, 0, 10).map { info ->
                        ExitReasonEntry(info.processName, "REASON_${info.reason}", info.timestamp, info.importance, info.pss)
                    }
                }.getOrDefault(emptyList())
            } else emptyList()
            val elf: ElfAlignmentReport? = null

            val ingested = timelineRepo.ingestUsageEventsSinceCheckpoint()
            telemetryIngestion.recordCoverage(
                collectorName = "UsageEvents",
                status = if (caps.hasUsageStats) "OK" else "RESTRICTED",
                detail = "Ingested $ingested events"
            )
            telemetryIngestion.recordCoverage("ScreenTime", if (screenTime.hasPermission) "OK" else "RESTRICTED", "${screenTime.apps.size} apps")
            telemetryIngestion.recordCoverage("BluetoothRF", if (!bluetoothRf.needsBluetoothPermission) "OK" else "RESTRICTED", "${bluetoothRf.bondedDevices.size} bonded")
            telemetryIngestion.recordCoverage("GNSS", if (gnss.hasLocationPermission) "OK" else "RESTRICTED", "${gnss.satellites.size} satellites")
            telemetryIngestion.recordCoverage("Hardware", "OK", "${hardware.socInfo} • ${hardware.abis}")
            val end = TimeUtils.nowUtcMs()
            val start = end - selectedTimelineHours * 60L * 60L * 1000L
            val summary = timelineRepo.queryBetween(start, end)

            val storageFast = storageTelemetry.collectFast()
            _uiState.update {
                it.copy(
                    capabilities = caps,
                    shizukuStatus = shizuku,
                    apiDiagnostics = diagnostics,
                    activeFailures = failures,
                    screenTime = screenTime,
                    storage = storageFast,
                    hardware = hardware,
                    bluetoothRf = bluetoothRf,
                    gnss = gnss,
                    linkAndInterfaces = linkInfo,
                    deepSleep = deepSleep,
                    exitReasons = exits,
                    elfReport = elf,
                    timelineSummary = summary
                )
            }

            delay(350L)
            refreshDailyUse()
            val topApps = storageTelemetry.queryTopAppStorage()
            val privacy = packageInventoryRepo.getOrRefreshInventory()

            val currentSnapshot = _uiState.value
            val powerSample = com.omnimonitor.app.telemetry.battery.PowerSample(
                elapsedMs = System.currentTimeMillis(),
                voltageMv = currentSnapshot.battery.voltageMv,
                currentUa = currentSnapshot.battery.currentMicroAmps?.toLong() ?: 0L,
                levelPercent = currentSnapshot.battery.levelPercent,
                tempDeciC = (currentSnapshot.battery.temperatureCelsius * 10).toInt()
            )
            val phase = com.omnimonitor.app.telemetry.battery.BatteryAndThermalDepth
                .classifyChargePhase(powerSample, currentSnapshot.battery.statusLabel == "Charging" || currentSnapshot.battery.statusLabel == "Full")
            val wakeCount = currentSnapshot.timelineSummary.notificationsFollowedByUnlock

            _uiState.update {
                it.copy(
                    storage = it.storage.copy(topApps = topApps),
                    privacyReports = privacy,
                    chargePhase = phase,
                    wakeCoincidencesCount = wakeCount
                )
            }

            val report = IntelligenceEngine.evaluate(_uiState.value)
            db.sprint0Dao().upsertInsights(report.insights)
            _uiState.update {
                it.copy(
                    healthScore = report.healthScore,
                    intelligenceInsights = report.insights
                )
            }
        }
    }

    fun toggleBlockedPackage(packageName: String) {
        LocalFirewallVpnService.toggleBlockedPackage(getApplication(), packageName)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startLiveTelemetry() {
        // Only while a screen or the web companion shows the values. Nothing in here may collect _uiState itself, or it
        // would count as a screen.
        val someoneIsLooking = combine(
            _uiState.subscriptionCount.map { it > 0 },
            webCompanionRuns
        ) { onScreen, onWeb -> onScreen || onWeb }.distinctUntilChanged()
        viewModelScope.launch(Dispatchers.IO) {
            someoneIsLooking
                .flatMapLatest { if (it) hub.live else emptyFlow() }
                .collect { sample -> runCatching { show(sample) }.onFailure { if (it is CancellationException) throw it } }
        }
    }

    private suspend fun show(sample: LiveSample) {
        val battery = sample.battery
        val cpuRam = sample.cpuRam
        if (sample.takenAtElapsedMs - batteryCurveAt >= 15_000L) {
            batteryCurveAt = sample.takenAtElapsedMs
            batteryRows = db.sampleDao().recentBatterySamples(BATTERY_ROWS)
        }
        val analytics = BatteryAnalytics.compute(
            batteryRows,
            battery.levelPercent,
            battery.statusLabel == "Charging" || battery.statusLabel == "Full"
        )
        val speedKb = (sample.network.rxBytesPerSec + sample.network.txBytesPerSec) / 1024f
        val ramPercent = if (cpuRam.totalRamBytes > 0L) cpuRam.usedRamBytes * 100f / cpuRam.totalRamBytes else 0f
        val capabilities = PermissionChecker.inspect(context)
        _uiState.update {
            val next = it.copy(
                capabilities = capabilities,
                network = if (sample.network.speedMeasured) sample.network else sample.network.copy(
                    rxBytesPerSec = it.network.rxBytesPerSec, txBytesPerSec = it.network.txBytesPerSec
                ),
                planUsage = sample.planUsage,
                cpuRam = cpuRam,
                battery = battery,
                batteryAnalytics = analytics,
                batteryHistoryLevels = batteryRows.take(60).reversed().map { row -> row.levelPercent.toFloat() },
                networkSpeedHistoryKb = if (sample.network.speedMeasured) (it.networkSpeedHistoryKb + speedKb).takeLast(30) else it.networkSpeedHistoryKb,
                ramUsageHistoryPercent = (it.ramUsageHistoryPercent + ramPercent).takeLast(30),
                radio = sample.radio.copy(internetHealth = it.radio.internetHealth),
                hotspot = sample.hotspot
            )
            val report = IntelligenceEngine.evaluate(next)
            next.copy(healthScore = report.healthScore, intelligenceInsights = report.insights)
        }
    }

    private fun observeFlows() {
        viewModelScope.launch {
            NotificationHistoryStore.events.collect { events ->
                _uiState.update { it.copy(notifications = events) }
            }
        }
        viewModelScope.launch {
            LocalFirewallVpnService.config(getApplication())
            LocalFirewallVpnService.state.collect { fw ->
                _uiState.update { it.copy(firewall = fw) }
            }
        }
        viewModelScope.launch {
            prefs.settings.collect { plan ->
                _uiState.update { it.copy(dataPlanSettings = plan) }
            }
        }
        viewModelScope.launch {
            db.sampleDao().observeHotspotSessions().collect { sessions ->
                _uiState.update { it.copy(hotspotSessions = sessions) }
            }
        }
        viewModelScope.launch {
            db.sampleDao().observeNotificationRecords(100).collect { records ->
                _uiState.update { it.copy(persistedNotifications = records) }
            }
        }
        viewModelScope.launch {
            LiveMonitorService.isRunning.collect { running ->
                _uiState.update { it.copy(isLiveServiceRunning = running) }
            }
        }
        viewModelScope.launch {
            db.sprint0Dao().observeCoverage(30).collect { entries ->
                _uiState.update { it.copy(coverageLedger = entries) }
            }
        }
        viewModelScope.launch {
            db.sprint0Dao().observeBootSessions().collect { boots ->
                _uiState.update { it.copy(bootSessions = boots) }
            }
        }
    }

    private companion object {
        const val FIRST_TIMELINE_PAGE = 500
        const val TIMELINE_PAGE = 200

        /** Six hours at one every 45 seconds. */
        const val BATTERY_ROWS = 480
    }
}
