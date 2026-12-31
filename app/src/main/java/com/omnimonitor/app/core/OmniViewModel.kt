package com.omnimonitor.app.core

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.omnimonitor.app.core.database.AppDatabase
import com.omnimonitor.app.core.database.entity.BootSessionEntity
import com.omnimonitor.app.core.database.entity.ChargeSessionEntity
import com.omnimonitor.app.core.database.entity.CollectorCoverageEntity
import com.omnimonitor.app.core.database.entity.CoverageLedgerEntity
import com.omnimonitor.app.core.database.entity.DeviceEventEntity
import com.omnimonitor.app.core.database.entity.HotspotSessionEntity
import com.omnimonitor.app.core.database.entity.IntelligenceInsightEntity
import com.omnimonitor.app.core.database.entity.NotificationRecordEntity
import com.omnimonitor.app.core.database.entity.SignalDeadzoneEntity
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
import com.omnimonitor.app.core.monitoring.MonitorRuntime
import com.omnimonitor.app.core.monitoring.MonitoringCoordinator
import com.omnimonitor.app.core.monitoring.PackageInventoryRepository
import com.omnimonitor.app.core.monitoring.TelemetryIngestion
import com.omnimonitor.app.core.monitoring.TelemetryWorker
import com.omnimonitor.app.core.permissions.CapabilityManager
import com.omnimonitor.app.core.shizuku.ShizukuBridge
import com.omnimonitor.app.core.shizuku.ShizukuStatus
import com.omnimonitor.app.core.timeline.BetweenWindowSummary
import com.omnimonitor.app.core.timeline.TimeUtils
import com.omnimonitor.app.core.timeline.TimelineRepository
import com.omnimonitor.app.core.web.WebCompanionServer
import com.omnimonitor.app.core.web.WebCompanionState
import com.omnimonitor.app.telemetry.battery.BatteryAnalytics
import com.omnimonitor.app.telemetry.battery.BatteryAnalyticsSnapshot
import com.omnimonitor.app.telemetry.battery.BatterySnapshot
import com.omnimonitor.app.telemetry.battery.BatteryTelemetry
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfSnapshot
import com.omnimonitor.app.telemetry.bluetooth.BluetoothRfTelemetry
import com.omnimonitor.app.telemetry.cpuram.CpuRamSnapshot
import com.omnimonitor.app.telemetry.cpuram.CpuRamTelemetry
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
import com.omnimonitor.app.telemetry.network.NetworkTelemetry
import com.omnimonitor.app.telemetry.notifications.NotificationEvent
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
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
    val burnRateConfidence: com.omnimonitor.app.telemetry.network.BurnRateConfidenceInterval? = null,
    val chargePhase: com.omnimonitor.app.telemetry.battery.ChargePhase = com.omnimonitor.app.telemetry.battery.ChargePhase.DISCHARGING,
    val drainAttribution: com.omnimonitor.app.telemetry.battery.DrainAttributionResult? = null,
    val wakeCoincidencesCount: Int = 0
)

class OmniViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val db = AppDatabase.getInstance(context)
    private val prefs = DataPlanPreferences(context)
    private val timelineRepo = TimelineRepository(context, db, prefs)
    private val coordinator = MonitoringCoordinator(context, db, prefs, timelineRepo)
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
        },
        omniAuthValidator = { header ->
            val configured = com.omnimonitor.app.core.automation.AutomationReceiver.getToken(context)
            com.omnimonitor.app.core.automation.AutomationReceiver.verifyToken(configured, header)
        }
    )

    private val networkTelemetry = NetworkTelemetry(context)
    private val screenTimeTelemetry = ScreenTimeTelemetry(context)
    private val storageTelemetry = StorageTelemetry(context)
    private val cpuRamTelemetry = CpuRamTelemetry(context)
    private val batteryTelemetry = BatteryTelemetry(context)
    private val radioTelemetry = RadioTelemetry(context)
    private val logReader = SystemLogReader()
    private val sensorTelemetry = SensorTelemetry(context)
    private val hardwareTelemetry = HardwareTelemetry(context)
    private val bluetoothRfTelemetry = BluetoothRfTelemetry(context)
    private val gnssTelemetry = GnssTelemetry(context)

    private val _uiState = MutableStateFlow(
        OmniUiState(
            dataPlanSettings = DataPlanSettings(
                appExperienceMode = DataPlanPreferences.getAppExperienceModeSync(context),
                onboardingCompleted = DataPlanPreferences.isOnboardingCompletedSync(context)
            )
        )
    )
    val uiState: StateFlow<OmniUiState> = _uiState.asStateFlow()

    private var selectedTimelineHours = 6
    private var lastPersistenceTick = 0L
    private var lastDeadzoneInsertMs = 0L
    private var lastObservedTransport: String? = null
    private var activeChargeSessionId: Long? = null
    private var lastChargingState: Boolean? = null

    init {
        TelemetryWorker.schedule(context)
        startLiveTelemetry()
        refreshHeavyCollectors()
        observeFlows()
    }

    fun selectTimelineWindow(hours: Int) {
        selectedTimelineHours = hours
        viewModelScope.launch(Dispatchers.IO) {
            val end = TimeUtils.nowUtcMs()
            val start = end - hours * 60L * 60L * 1000L
            val summary = timelineRepo.queryBetween(start, end)
            _uiState.update { it.copy(timelineSummary = summary) }
        }
    }

    fun selectCustomTimelineRange(startUtc: Long, endUtc: Long) {
        val safeStart = minOf(startUtc, endUtc)
        val safeEnd = maxOf(startUtc, endUtc)
        viewModelScope.launch(Dispatchers.IO) {
            val summary = timelineRepo.queryBetween(safeStart, safeEnd)
            _uiState.update { it.copy(timelineSummary = summary) }
        }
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
        }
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

    fun toggleBleScan() {
        bluetoothRfTelemetry.toggleBleScan {
            _uiState.update { it.copy(bluetoothRf = bluetoothRfTelemetry.sample()) }
        }
    }

    fun toggleWebCompanion(allowTailscale: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val next = if (_uiState.value.webCompanion.isRunning) {
                webCompanionServer.stop()
            } else {
                webCompanionServer.start(allowTailscale = allowTailscale)
            }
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
        webCompanionServer.stop()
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

    fun refreshHeavyCollectors() {
        viewModelScope.launch(Dispatchers.IO) {
            telemetryIngestion.recordBootSessionIfNeeded()
            val caps = PermissionChecker.inspect(context)
            val shizuku = ShizukuBridge.inspect(context)
            val diagnostics = capabilityManager.evaluateAndRecordTransitions()
            val failures = monitorRuntime.runFailureDetectors(
                diagnostics = diagnostics,
                vpnShouldBeActive = _uiState.value.firewall.blockedPackages.isNotEmpty(),
                vpnActuallyActive = _uiState.value.firewall.isActive,
                dbError = null
            )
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
            val topApps = storageTelemetry.queryTopAppStorage()
            val privacy = packageInventoryRepo.getOrRefreshInventory()

            val currentSnapshot = _uiState.value
            val dailyMbSample = listOf(
                (currentSnapshot.network.mobileBytes24h / (1024.0 * 1024.0)).coerceAtLeast(0.1)
            )
            val remainingMb = (currentSnapshot.dataPlanSettings.mobileQuotaMb -
                (currentSnapshot.network.mobileBytes24h / (1024.0 * 1024.0))).coerceAtLeast(0.0)
            val burnConfidence = com.omnimonitor.app.telemetry.network.NetworkAccountingDepth
                .computeBurnRateConfidence(dailyMbSample, remainingMb)
            val powerSample = com.omnimonitor.app.telemetry.battery.PowerSample(
                elapsedMs = System.currentTimeMillis(),
                voltageMv = currentSnapshot.battery.voltageMv,
                currentUa = currentSnapshot.battery.currentMicroAmps?.toLong() ?: 0L,
                levelPercent = currentSnapshot.battery.levelPercent,
                tempDeciC = (currentSnapshot.battery.temperatureCelsius * 10).toInt()
            )
            val phase = com.omnimonitor.app.telemetry.battery.BatteryAndThermalDepth
                .classifyChargePhase(powerSample, currentSnapshot.battery.statusLabel == "Charging" || currentSnapshot.battery.statusLabel == "Full")
            val appWeights = currentSnapshot.screenTime.apps.take(5).associate { app ->
                app.appName to app.foregroundTimeMs.toDouble()
            }
            val drainRate = currentSnapshot.batteryAnalytics.ratePercentPerHour?.let { kotlin.math.abs(it).toDouble() } ?: 0.0
            val drainAttr = com.omnimonitor.app.telemetry.battery.BatteryAndThermalDepth
                .attributeDrainWithUnattributed(appWeights, drainRate * 6.0)
            val wakeCount = currentSnapshot.timelineSummary.notificationsFollowedByUnlock

            _uiState.update {
                it.copy(
                    storage = it.storage.copy(topApps = topApps),
                    privacyReports = privacy,
                    burnRateConfidence = burnConfidence,
                    chargePhase = phase,
                    drainAttribution = drainAttr,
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

    private fun startLiveTelemetry() {
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                val net = networkTelemetry.sample()
                val cpuRam = cpuRamTelemetry.sample()
                val battery = batteryTelemetry.sample()
                val radio = radioTelemetry.sample(_uiState.value.radio.internetHealth)
                val prevTransport = lastObservedTransport
                if (prevTransport != null && prevTransport != radio.activeTransport) {
                    timelineRepo.recordNetworkSwitch(prevTransport, radio.activeTransport)
                }
                lastObservedTransport = radio.activeTransport
                val hotspot = coordinator.sampleHotspotStateAndAccounting()
                coordinator.syncHotspotSessionIfChanged(hotspot)

                val isChargingNow = battery.statusLabel == "Charging"
                if (lastChargingState != isChargingNow) {
                    lastChargingState = isChargingNow
                    if (isChargingNow) {
                        activeChargeSessionId = db.sprint0Dao().insertChargeSession(
                            ChargeSessionEntity(
                                startTimestampUtc = TimeUtils.nowUtcMs(),
                                startPercent = battery.levelPercent,
                                avgPowerWatts = battery.powerWatts,
                                chargerQuality = battery.chargerQuality,
                                bootId = TimeUtils.bootId()
                            )
                        )
                    } else {
                        activeChargeSessionId?.let { id ->
                            db.sprint0Dao().closeChargeSession(id, TimeUtils.nowUtcMs(), battery.levelPercent)
                            activeChargeSessionId = null
                        }
                    }
                }
                val now = TimeUtils.nowUtcMs()
                val isDeadzone = radio.activeTransport == "Offline" || (radio.activeTransport == "Wi-Fi" && radio.wifiRssiDbm in -119..-85)
                if (isDeadzone && now - lastDeadzoneInsertMs >= 60_000L) {
                    lastDeadzoneInsertMs = now
                    db.sprint0Dao().insertDeadzone(
                        SignalDeadzoneEntity(
                            timestampUtc = now,
                            transport = radio.activeTransport,
                            rssiDbm = radio.wifiRssiDbm,
                            detail = "Weak/Offline signal",
                            bootId = TimeUtils.bootId()
                        )
                    )
                }

                if (now - lastPersistenceTick >= 30_000L) {
                    lastPersistenceTick = now
                    timelineRepo.recordBatterySample(
                        levelPercent = battery.levelPercent,
                        temperatureC = battery.temperatureCelsius,
                        voltageMv = battery.voltageMv,
                        currentMicroAmps = battery.currentMicroAmps,
                        statusLabel = battery.statusLabel,
                        isCharging = battery.statusLabel == "Charging" || battery.statusLabel == "Full"
                    )
                    timelineRepo.recordNetworkSample(
                        rxBytesPerSec = net.rxBytesPerSec,
                        txBytesPerSec = net.txBytesPerSec,
                        wifiBytes24h = net.wifiBytes24h,
                        mobileBytes24h = net.mobileBytes24h,
                        tetheringBytes24h = hotspot.tetheringBytes24h,
                        activeTransport = radio.activeTransport
                    )
                    coordinator.checkDataPlanAlerts(net.mobileBytes24h)
                    coordinator.checkBatteryHealthAlert(
                        battery.levelPercent,
                        battery.statusLabel == "Charging"
                    )
                }

                val battSamples = db.sampleDao().recentBatterySamples(60)
                val battAnalytics = BatteryAnalytics.compute(
                    battSamples,
                    battery.levelPercent,
                    battery.statusLabel == "Charging" || battery.statusLabel == "Full"
                )
                val battCurve = battSamples.reversed().map { it.levelPercent.toFloat() }
                val speedKb = ((net.rxBytesPerSec + net.txBytesPerSec) / 1024f)
                val ramPct = if (cpuRam.totalRamBytes > 0L) {
                    (cpuRam.usedRamBytes.toFloat() / cpuRam.totalRamBytes.toFloat()) * 100f
                } else 0f
                val caps = PermissionChecker.inspect(context)
                val snapshotForEval = _uiState.value.copy(
                    capabilities = caps,
                    network = net,
                    cpuRam = cpuRam,
                    battery = battery,
                    batteryAnalytics = battAnalytics,
                    batteryHistoryLevels = battCurve,
                    radio = radio,
                    hotspot = hotspot
                )
                val report = IntelligenceEngine.evaluate(snapshotForEval)

                _uiState.update {
                    it.copy(
                        capabilities = caps,
                        network = net,
                        cpuRam = cpuRam,
                        battery = battery,
                        batteryAnalytics = battAnalytics,
                        batteryHistoryLevels = battCurve,
                        networkSpeedHistoryKb = (it.networkSpeedHistoryKb + speedKb).takeLast(30),
                        ramUsageHistoryPercent = (it.ramUsageHistoryPercent + ramPct).takeLast(30),
                        radio = radio,
                        hotspot = hotspot,
                        healthScore = report.healthScore,
                        intelligenceInsights = report.insights
                    )
                }
                delay(1500L)
            }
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
        viewModelScope.launch {
            gnssTelemetry.observeSatellites().collect { sats ->
                _uiState.update { state ->
                    state.copy(gnss = state.gnss.copy(satellites = sats))
                }
            }
        }
    }
}
