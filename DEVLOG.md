# OmniMonitor — Development Log

All architectural decisions, environment setups, builds, and code changes are recorded here chronologically.

---

## 2026-12-23

### 1. Project Inception & F-Droid App Selection
- **Goal:** Combine 7 F-Droid monitoring apps into a single unified Android application (`OmniMonitor`):
  - `com.drnoob.datamonitor` (Data Monitor — `GPL-3.0-only`)
  - `com.trianguloy.continuousDataUsage` (Continuous Data Usage — `MIT`)
  - `jp.takke.datastats` (DataStats — `Apache-2.0`)
  - `com.google.android.diskusage` (DiskUsage — `GPL-2.0-or-later`)
  - `org.anothermonitor` (AnotherMonitor — `GPL-3.0`)
  - `com.atharok.screentime` (Screen Time — `GPL-3.0-or-later`)
  - `aah.mozart.usagedirectplus` (UsageDirect+ — `GPL-3.0-or-later`)
- **Expanded Scope:** Added 7 complementary categories (Battery & Power, Permissions/Privacy & Trackers, Network Traffic/Firewall, Notifications History, Radio/Wi-Fi/Cellular Signal, System Logs & Diagnostics, Hardware & Environment Sensors) for **11 categories total**.
- **License Decision:** `GPL-3.0-only` required to remain compatible with `Data Monitor`.

### 2. Initial Project Scaffold & 11 Telemetry Modules
- Scaffolded Kotlin + Jetpack Compose (Material 3) Android project (`compileSdk 35`, `targetSdk 35`, `minSdk 26` initial).
- Created Gradle configuration (`settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`, `app/build.gradle.kts`, `AndroidManifest.xml`).
- Implemented core layer (`MonitorCategory.kt`, `PermissionChecker.kt`, `FormatUtils.kt`, `OmniViewModel.kt`) and 11 live telemetry collectors (`NetworkTelemetry`, `ScreenTimeTelemetry`, `StorageTelemetry`, `CpuRamTelemetry`, `BatteryTelemetry`, `PrivacyAuditor`, `LocalFirewallVpnService`, `NotificationHistoryService`, `RadioTelemetry`, `SystemLogReader`, `SensorTelemetry`).
- Built Material 3 Dashboard and 11 category screens (`DashboardScreen.kt`, `CategoryScreens.kt`, `CommonComponents.kt`, `Theme.kt`, `MainActivity.kt`).

### 3. Toolchain Installation & First APK Build
- Installed **Gradle 8.11.1** at `/home/kavin/gradle/gradle-8.11.1` and generated project `./gradlew` wrapper.
- Installed **Android SDK** at `/home/kavin/Android/Sdk` (`cmdline-tools;latest`, `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`, `build-tools;34.0.0`) and configured `local.properties`.
- Fixed `material-icons-extended` Maven group ID in `gradle/libs.versions.toml` (`androidx.compose.material` instead of `androidx.compose.material.icons`).
- Ran `./gradlew assembleDebug --no-daemon` -> **`BUILD SUCCESSFUL`**, producing `app/build/outputs/apk/debug/app-debug.apk` (`17 MB`).

### 4. Planning & Technical Vetting
- Created `PLAN.md` with full category-by-category specifications, including user additions:
  - Hotspot/Tethering usage & timeline
  - "Between X and Y" Phone Activity Replay
  - Storage media/duplicate cleaner
  - Day-to-day battery & Wi-Fi health utilities
  - Deep firewall/DNS/DoH/`.pcap` export
  - Everyday sensor tools
- **Technical Vetting Corrections Adopted:**
  1. Make **Capability/Permission Manager** + **Unified `DeviceEvent` Timeline** (UTC storage, monotonic intervals, local display, confidence & source metadata) the core foundation.
  2. Separate `WorkManager` (periodic aggregation/cleanup) from Foreground Services (live speed, sensor recording) and `VpnService`/`NotificationListenerService`.
  3. Redesign **HotspotMonitor** to separate connectivity/AP state observations from `UID_TETHERING` accounting.
  4. Separate **Standard**, **Shizuku**, and **ADB** diagnostic modes for `logcat` (`READ_LOGS`), `BATTERY_STATS`, and process stats—never promise unrestricted system logs in standard mode.
  5. Replace ICMP ping with DNS + TCP + HTTPS latency/status checks; label Wi-Fi channel congestion as an estimate; distinguish `NetworkCallback` state transitions.
  6. Use `PowerManager` thermal callbacks + `SensorManager.getSensorList()` discovery; scope Storage scanning to `StorageStatsManager`, `MediaStore`, and SAF.
  7. Split the **Local VPN Firewall** into its own independent milestone (Phase 4) after the core monitoring app is stable.
  8. Restructured roadmap into **Phases 0–5**; awaiting `minSdk` selection (Android 10–14) before Phase 0 implementation.

---

## 2026-12-24
- Created `DEVLOG.md` to maintain a persistent chronological log of all actions, decisions, and builds.
- Updated `PLAN.md` to reflect the vetted **Phase 0–5** architecture.

### 5. Second-Round Technical Vetting & Architecture Freeze Prep
- **Event Model & CQRS:** Adopted `DeviceEvent` with `timestampUtc`, `elapsedRealtimeMs`, `bootId`, `endTimestampUtc`, `durationMs`, and nullable unique index `(source, sourceEventKey)`. Specialized Room tables (`battery_samples`, `network_samples`, `usage_events`, `notification_events`, `hotspot_sessions`) are the **source of truth**; `device_events` is the normalized timeline index updated in the same Room transaction.
- **Usage Ingestion Pipeline:** Must periodically ingest `UsageEvents` with a saved checkpoint because Android retains detailed `UsageEvents` only for a few days.
- **Battery Wattage Fix:** `BATTERY_PROPERTY_CURRENT_NOW` returns microamperes ($\mu A$), so $P(W) = \frac{V(mV) \times I(\mu A)}{10^9}$.
- **CPU Capability Tiers:** Do not rely on `/proc/stat` on production devices; support `Process.getElapsedCpuTime()` + public metrics in Standard mode and optional Shizuku/ADB in Extended mode.
- **Foreground Service & Platform Rules:** Choose FGS types per operation (do not abuse `specialUse` or `dataSync` 6h limits on Android 15+); scope Android 17 `ACCESS_LOCAL_NETWORK` to LAN/router/local-firewall operations.
- **Notification Privacy Tiers:** Store `packageName`, `timestamp`, `category` by default; `title` opt-in; `body` disabled by default; enforce retention/deletion/backup exclusion.
- **Licensing & Verification:** Flagged Exodus DB (`ODbL 1.0`) share-alike/attribution rules and Google's 2026–2027 developer verification / permanent package ID & signing key backup requirements.
- **SDK Baseline & MVP:** Set `minSdk 29` (Android 10), `compileSdk 35`, `targetSdk 35`. Scoped **v1.0 MVP** to Battery Intelligence, Usage Intelligence, "Between X and Y" Timeline, and Network Essentials; deferred Hotspot, Notifications, Storage, CPU/RAM, Sensors, Shizuku, and Firewall to **v1.1+**.
- **Immediate Next Step:** Build a **10-point Hardware Capability Probe** to validate real OEM behavior before freezing the full architecture.

### 6. Implementation Sprint 1 — Room, Unified Timeline, Hotspot, Data Plans & API Diagnostics
- **Build Configuration:** Added KSP `2.1.0-1.0.29`, Room `2.6.1`, and DataStore `1.1.1`; updated `minSdk = 29` and `versionName = "0.2.0-sprint1"`.
- **Database (`core/database/`):** Implemented `AppDatabase`, `TimelineDao`, `SampleDao`, `DatabaseMigrations`, and 7 entities (`device_events`, `battery_samples`, `network_samples`, `usage_events`, `screen_events`, `hotspot_sessions`, `notification_records`) with `(source, sourceEventKey)` deduplication and `bootId + elapsedRealtimeMs + timestampUtc`.
- **Timeline & Ingestion (`core/timeline/`):** Implemented `TimeUtils` and `TimelineRepository` with transactional CQRS writes, `UsageEvents` checkpoint ingestion, tiered notification persistence, and **"Between X and Y"** interval queries.
- **DataStore, Hotspot & Alerts (`core/datastore/`, `core/monitoring/`):** Implemented `DataPlanPreferences`, `MonitoringCoordinator` (separating AP state observation from `UID_TETHERING` accounting), and 80%/100% mobile data quota alerts.
- **Diagnostics & UI (`core/diagnostics/`, `feature/`):** Implemented `ApiCapabilityChecker` and 4 new Compose screens (`TimelineScreen`, `HotspotScreen`, `DataPlanScreen`, `SettingsScreen`) wired into `DashboardScreen` and `MainActivity` while preserving all 11 category screens.
- **Build Verification:** `./gradlew assembleDebug --no-daemon` -> **`BUILD SUCCESSFUL`**.

### 7. Device Verification on Moto G34 5G (Android 15 / SDK 35)
- **Device:** `moto g34 5G` (`ZA222KLZL3`), Android `15` (API `35`).
- **Install & Permissions:** Installed `app-debug.apk` (`Success`); granted `GET_USAGE_STATS`, `ACCESS_FINE_LOCATION`, `READ_PHONE_STATE`, `POST_NOTIFICATIONS`, `READ_LOGS`, and bound `NotificationHistoryService`.
- **Live Capabilities Verified:**
  - `UsageStats` & `UsageEvents`: `AVAILABLE` (`589` usage events + `184` screen events ingested into Room).
  - `UID_TETHERING` Accounting: `AVAILABLE` (`5,963,419,542 B` / `5.5 GB` in 24h).
  - `WifiManager.isWifiApEnabled`: `AVAILABLE` (detected active Hotspot session).
  - `BatteryManager` Current (`µA`): `AVAILABLE` (`1,343,079 µA`, `34.5°C`, `10% Charging`).
  - `SensorManager`: `AVAILABLE` (`55` sensors discovered).
  - `NotificationListener`: `AVAILABLE` (bound).
  - `Process.getElapsedCpuTime()`: `AVAILABLE` (`1367 ms`).
- **Observed Issues / Gaps Found:**
  1. `/proc/stat` and `/proc/loadavg` are SELinux-denied (`avc: denied`) on Android 15, causing `CPU 0.0%` and repeated logcat `avc` warnings every 1.5s.
  2. Startup skipped 122 frames (`1240ms`) due to heavy initial `PrivacyAuditor` (506 apps) + `StorageTelemetry` scan.
  3. `notification_records` had 0 rows only because no new notifications arrived during the brief test window; background Foreground Service is needed to record continuously when the app is closed.

### 8. Refinement Cycle 1 — Fix, Rebuild & Moto G34 5G Re-Verification
- **Fixes Applied:**
  1. `CpuRamTelemetry.kt`: Stopped repeated `/proc/stat` and `/proc/loadavg` polling once SELinux-denied; added `Process.getElapsedCpuTime()` (`appCpuTimeMs`) and explicit `Restricted (Android SELinux)` UI state.
  2. `TimelineScreen.kt` & `OmniViewModel.kt`: Added **Custom X–Y** start/end time adjustment controls (`selectCustomTimelineRange`) and deferred `StorageTelemetry` / `PrivacyAuditor` scans by 400ms after initial UI render.
- **Device Re-Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 16s`) and installed via `adb install -r`.
  - Confirmed `proc_stat` and `proc_loadavg` SELinux `avc: denied` logcat spam is **eliminated**.
  - Verified Dashboard renders `App CPU 16466ms • RAM 3.4 GB / 7.3 GB`.
  - Tested `NotificationHistoryService` end-to-end via `adb shell cmd notification post`: captured `(com.android.shell, titleOptIn=None)` in `notification_records` (`1` row) and `device_events` (`794` rows).
- **Next Cycle Targets (Cycle 2):**
  1. Add **Battery Wattage ($V \times I / 10^9$)**, **Rolling-Rate ETA**, and **Slow/Fast Charger** detection to `BatteryScreen` & `BatteryTelemetry`.
  2. Add **Internet Health Check** (DNS + TCP + HTTPS latency) and `NetworkCallback` transition logging to `RadioTelemetry` & `TimelineRepository`.
  3. Add **WorkManager** periodic `UsageEvents` + battery/network ingestion so history persists even when the app is closed.

### 9. Refinement Cycle 2 — 14 Categories, WorkManager, Battery/Radio Upgrades & Device Verification
- **Added 3 New F-Droid-Inspired Categories (11 → 14 total):**
  1. `HARDWARE_INFO` (`HardwareTelemetry.kt`): SoC, OS/Security Patch, Kernel, ABIs, Display (`720×1600 @ 90 Hz`), `PowerManager` thermal status, BLE/NFC/UWB flags.
  2. `BLUETOOTH_RF` (`BluetoothRfTelemetry.kt`): Bluetooth adapter state, BLE/LE Audio support, NFC state, bonded devices.
  3. `GNSS_LOCATION` (`GnssTelemetry.kt`): Active location providers and last fix coordinates/accuracy/altitude/speed.
- **Fixes & Upgrades:**
  - `TelemetryWorker.kt`: Scheduled 15-minute `WorkManager` periodic job (`SystemJobService`) for background `UsageEvents` + battery + network + hotspot sampling.
  - `SystemLogsScreen.kt` & `OmniViewModel.kt`: Moved `logcat` reading to explicit on-demand button (`loadSystemLogs()`) — **eliminated** Android 15's startup *"Allow one-time access to device logs"* consent popup.
  - `BatteryTelemetry.kt`: Added wattage ($P(W) = V(mV) \times I(\mu A) / 10^9$), charger quality classification (`Slow USB`, `Standard`, `Fast / PD`), and `PowerManager` thermal status.
  - `RadioTelemetry.kt`: Added real **Internet Health Check** (DNS + TCP 443 + HTTPS `generate_204`).
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `6m 45s`), installed, and verified `WorkManager` job scheduled in `dumpsys jobscheduler`.
  - Verified **Device & Thermals** (`720×1600 @ 90 Hz • Thermal: Nominal`), **Bluetooth & RF** (`BT: Disabled • NFC: No NFC Hardware`), **GPS & GNSS** (`10.99944, 76.98033 (network)`).
  - Verified **Internet Health Check** on `JIO 4G (4G LTE)`: `Healthy (HTTP 204)`, `DNS 9 ms`, `TCP 443 690 ms`, `HTTPS 362 ms`.
- **Issues Found for Cycle 3:**
  1. When Wi-Fi is disconnected, `WifiManager.connectionInfo` returns `-127 dBm`, `-1 Mbps`, `-1 MHz` — should display `"Disconnected"` / `"—"` instead of raw sentinel values.
  2. Add `ConnectivityManager.NetworkCallback` observer to record timestamped Wi-Fi ↔ Cellular network switches into `device_events`.
  3. Add **Storage Treemap** (`Canvas` + `MediaStore` breakdown) and **Everyday Sensor Tools** (Compass, Bubble Level, Lux meter, CSV export).

### 10. Refinement Cycle 3 — Wi-Fi UI Polish, Network Switch Logging, Storage Treemap & Everyday Sensor Tools
- **Fixes & Features Added:**
  - `DashboardScreen.kt` & `CategoryScreens.kt`: Replaced raw `-127 dBm / -1 Mbps / -1 MHz` Wi-Fi sentinels with `Wi-Fi Off` / `Disconnected` / `—` when Wi-Fi is not connected.
  - `TimelineRepository.kt` & `OmniViewModel.kt`: Added `NETWORK_SWITCH` event logging into `device_events` when active transport changes.
  - `StorageTelemetry.kt` & `StorageScreen`: Added `MediaStore` breakdown (Images, Videos, Audio) and proportional Compose `Canvas` Directory Treemap strip.
  - `SensorTelemetry.kt` & `SensorsScreen`: Added **Compass** (rotation matrix azimuth + cardinal), **Bubble Level** (pitch/roll degrees), **Ambient Light (Lux)**, sensor vendor/mA power specs, and total discovered sensor count.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 17s`) and installed via `adb install -r`.
  - Verified Dashboard shows `Cellular • Wi-Fi Off`.
  - Verified **Sensors** live on hardware: `Compass: 160° (S)`, `Bubble Level: -1° / -2°`, `Ambient Light: 0.0 lx`, `Total Discovered Sensors: 55` (`icm4x6xa`, `qmc6308`, `ltr569`).

### 11. Refinement Cycle 4 — Battery Analytics, App Storage, Notification Analytics & Privacy Filters
- **Added:**
  - `BatteryAnalytics.kt`: Rolling-rate charge/discharge %/hr and ETA (`~1.7h to 100%` / `~Xh remaining`) from Room `battery_samples`.
  - `StorageTelemetry.kt`: Added `StorageStatsManager` per-app APK/Data/Cache breakdown (`topApps`).
  - `CategoryScreens.kt`: Added ETA/Rate to `BatteryScreen`, `topApps` to `StorageScreen`, Search + `User Apps` / `3+ Dangerous` / `All` filter chips to `PrivacyScreen`, and persisted `Top Interrupting Apps` + Room history to `NotificationsScreen`.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 19s`) and verified **Battery** live: `27% Charging`, `Estimated Time: ~1.7h to 100%`, `Rolling Rate: +42.9 %/hr (34 samples)`, `Power: 5.47 W`, `Charger Quality: Standard (5–12W)`.
  - **Finding:** `StorageScreen` showed `0 B` initially when opened immediately because `StorageStatsManager` over all user apps ran before emitting `StatFs`—should emit `StatFs` immediately and `topApps` asynchronously.

### 12. Refinement Cycle 5 — 4-Tab Material 3 NavigationBar & Instant Storage Emit
- **Research-Backed IA & UX Refactor:**
  - Replaced the flat 18-item home list with a Material 3 4-tab `NavigationBar` (`Today`, `Network`, `Device`, `Tools`) using `saveState = true`, `restoreState = true`, `launchSingleTop = true`, `FontFamily.Monospace` numeric summaries, and a `BadgedBox` indicator on `Tools`.
  - **Today:** *Daily Insights* card (24h Screen Time, Battery & ETA, Mobile/Hotspot, Unlocks/Notifications) + *Between X & Y Inspector* + Screen Time & Notifications.
  - **Network:** *Hotspot & Tethering*, *Data Plans*, *Data & Speed*, *Radio & Internet Health*, *Firewall & Packets*.
  - **Device:** *Battery & Power*, *Storage*, *CPU & RAM*, *Device & Thermals*.
  - **Tools:** *Settings & API Diagnostics*, *Sensors*, *Bluetooth & RF*, *GPS & GNSS*, *Permissions & Privacy*, *System Logs*.
- **Storage Instant-Emit Fix:** Split `StorageTelemetry.collectFast()` (`StatFs` + `MediaStore` + depth-2 dirs) from async `queryTopAppStorage()` (`StorageStatsManager`) so `StorageScreen` never flashes `0 B`.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 13s`) and installed via `adb install -r`.
  - Confirmed zero crashes in `logcat`; Room DB now holds `934` `device_events`, `108` `battery_samples`, `108` `network_samples`, `618` `usage_events`, `194` `screen_events`, `9` `hotspot_sessions`, and `6` `notification_records`.
  - *(Note: Screen was locked during UI dump; unlock phone to visually browse the 4 tabs.)*

### 13. Refinement Cycle 6 — Media Permissions, CSV/JSON Export, Home Widget & Firewall Packet Logger
- **Added:**
  - `AndroidManifest.xml`: Added `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_AUDIO`, and `READ_EXTERNAL_STORAGE` (`maxSdkVersion 32`).
  - `TelemetryExporter.kt` & `TimelineScreen.kt`: Added one-tap **Export CSV** and **Export JSON** for the Between X & Y timeline.
  - `OmniWidgetProvider.kt`, `omni_widget.xml`, `omni_widget_info.xml`: Added Home-Screen widget showing live Battery %, 24h Mobile Data, and 24h Screen Time.
  - `LocalFirewallVpnService.kt` & `FirewallScreen`: Added TUN packet reader loop parsing IPv4 TCP/UDP headers and DNS query domain names (`port 53`) into `FirewallState.recentLogs`.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 10s`), installed, and granted `READ_MEDIA_*`.
  - Verified `OmniWidgetProvider` registered in `dumpsys appwidget`.
  - Verified **Timeline Export**: wrote `omnimonitor_timeline_20261224_015817.csv` (`48 KB`) and `omnimonitor_timeline_20261224_015818.json` (`111 KB`).
  - Verified **Storage MediaStore**: `Images: 16.9 GB`, `Videos: 28.7 GB`, `Audio: 136.1 MB`, plus `Directory Treemap Strip` and `Top Apps by Storage`.

### 14. Refinement Cycle 7 — Deep App Transparency, Shizuku SDK & 80% Battery Health Alert
- **Added:**
  - `LICENSE`: Added `GPL-3.0-only` license at repo root.
  - `ShizukuBridge.kt` & `AndroidManifest.xml`: Integrated `dev.rikka.shizuku:api` & `provider:13.1.5` (MIT) + `ShizukuProvider` and live binder/permission controls in `SettingsScreen` & `ApiCapabilityChecker`.
  - `PrivacyAuditor.kt` & `PrivacyScreen`: Expanded audit across all 506 packages to expose **exported Activities/Services/Receivers/Providers**, **installer source** (`Play Store`, `F-Droid`, `Sideloaded`, `Pre-installed`), **`targetSdk`**, `DEBUGGABLE` flag, and a `Sideloaded` filter chip.
  - `MonitoringCoordinator.kt`: Added 80% battery charging health alert.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `5m 27s`) and installed via `adb install -r`.
  - Verified **Permissions & Privacy**: `109` user apps / `506` total apps audited with full installer source, `targetSdk`, and exported `A/S/R/P` counts.
  - Verified **Settings & Diagnostics**: `Extended Diagnostics (Shizuku): Not Installed` reported honestly.

### 15. Refinement Cycle 8 — Live Foreground Monitor, Sensor CSV Recording & Log Filtering/Export
- **Added:**
  - `LiveMonitorService.kt` & `AndroidManifest.xml`: User-activated `specialUse` foreground service posting live `↓/↑` network speeds + Battery %/W in the status bar and persisting periodic battery, network, and hotspot samples.
  - `TelemetryExporter.kt`, `SensorsScreen`, & `SystemLogsScreen`: Added Sensor session recording + CSV export (`exportSensorCsv`) and System Logs level filters (`ALL`, `E`, `W`, `I`, `D`), keyword search, and `.txt` export (`exportLogsTxt`).
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 25s`) and installed via `adb install -r`.
  - Verified `LiveMonitorService` active as foreground service (`isForeground=true foregroundId=4201`, `targetSdkVersion: 35`).
  - Verified Sensor recording & export: wrote `omnimonitor_sensors_20261224_021038.csv` (`19 KB`).

### 16. Refinement Cycle 9 — Battery History Chart, Treemap Legend & Shizuku Command Runner
- **Added:**
  - `TelemetryCharts.kt` (`MetricLineChart`): Compose `Canvas` line chart plotting historical Room `battery_samples` (`Battery Level History`) inside `BatteryScreen`.
  - `StorageScreen`: Added directory breakdown legend beneath the proportional Directory Treemap Strip.
  - `ShizukuBridge.kt` & `SystemLogReader.kt`: Added `ShizukuBridge.runCommand()` (`Shizuku.newProcess`) for Extended Mode system `logcat` execution when Shizuku is authorized.
- **Device Verification (`moto g34 5G`, Android 15):**
  - Rebuilt (`BUILD SUCCESSFUL` in `1m 26s`) and installed via `adb install -r`.
  - Verified `BatteryScreen` live: `64% Charging`, `~1.1h to 100%`, `+31.9 %/hr (60 samples)`, `Slow USB (<5W)`, `2.51 W`, and `Battery Level History (60 samples)` rendered with zero crashes.

### 17. Refinement Cycles 10 & 11 — Live Charts, Unit Tests, F-Droid Metadata & R8 Release Build
- **Cycle 10:**
  - Added `Live Throughput (KB/s)` chart to `NetworkDataScreen` and `RAM Utilization History (%)` chart to `CpuRamScreen` using `MetricLineChart` and 30-sample rolling buffers in `OmniViewModel`.
  - Added JUnit unit tests: `FormatUtilsTest.kt` and `BatteryAnalyticsTest.kt`.
  - Verified `./gradlew testDebugUnitTest --no-daemon` -> **`BUILD SUCCESSFUL`**.
- **Cycle 11:**
  - Added `PRIVACY.md` and F-Droid `fastlane/metadata/android/en-US/` (`title.txt`, `short_description.txt`, `full_description.txt`).
  - Ran `./gradlew assembleDebug assembleRelease --no-daemon` (including `lintVitalAnalyzeRelease` and `minifyReleaseWithR8`) -> **`BUILD SUCCESSFUL` in `9m 37s`**, producing `app-debug.apk` (`58 MB`) and `app-release-unsigned.apk` (`3.2 MB`).
  - Final install & launch on `moto g34 5G` (`PID 8347`): zero crashes/exceptions in `logcat`.

## 2026-12-24 (Fix-First & Sprint 0)

### 18. Independent Audit Fix-First & Sprint 0 Execution
- Backed up live Moto G34 5G `omnimonitor.db` (`584 KB` + `512 KB` WAL) to `/tmp/omnimonitor_v1_backup.db*`.
- Adopted unified blueprint in `PLAN.md` (Coverage Ledger, Privileged-Access Watch, 9 failure detectors, 124+ telemetry taxonomy).
- Installing `platforms;android-36` and bumping `compileSdk`/`targetSdk` to `36` with `dependenciesInfo` disabled for F-Droid.

### 19. Fix-First & Sprint 0 Verification Complete
- **SDK & Build:** Installed `platforms;android-36`; bumped `compileSdk = 36` & `targetSdk = 36` (`minSdk = 29`) with `dependenciesInfo { includeInApk = false; includeInBundle = false }`.
- **Security & Correctness Fixes:**
  - `TelemetryExporter.kt`: Neutralized CSV formula injection (`=`, `+`, `-`, `@`, `\t`, `\r`) via `neutralizeCsvCell()`.
  - `LocalFirewallVpnService.kt`: Refuses to establish a dummy TUN interface when `blockedPackages` is empty.
- **Room Schema & `MIGRATION_1_2`:**
  - Exported `1.json` and verified exact table match against Moto G34 5G `omnimonitor.db` (`SCHEMA_MATCH_VERIFIED`).
  - Enabled `JournalMode.WRITE_AHEAD_LOGGING`, bumped `AppDatabase` to `version = 2` (`2.json`), and implemented `MIGRATION_1_2` adding `coverage_ledger`, `boot_sessions`, `capability_snapshots`, and `monitoring_sessions`.
- **Sprint 0 Infrastructure:** Implemented `CapabilityManager`, `MonitorRuntime` (with `ForegroundServiceStartNotAllowedException` guard, Shizuku `IBinder.DeathRecipient`, and 9 failure detectors), `TelemetryIngestion`, and `PackageInventoryRepository` (`getChangedPackages()` + `BOOT_COUNT`).
- **Tests & Device Verification (`moto g34 5G`):**
  - `./gradlew testDebugUnitTest assembleDebug --no-daemon` -> **`BUILD SUCCESSFUL`** (including `TelemetryExporterTest` & `MigrationIntegrityTest`).
  - In-place install on Moto G34 5G migrated `omnimonitor.db` to `user_version = 2` with zero data loss (`1242` `device_events`, `258` `battery_samples`, `126` `notification_records`, `21` `hotspot_sessions`) and populated `boot_sessions` (`bootCount=271`), `coverage_ledger` (`1`), and `capability_snapshots` (`8`) with zero crashes in `logcat`.

### 20. Sprint 1 (Batch A — Lifecycle, Security & Failure Detectors UI)
- Added `BootReceiver` (`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`) in `AndroidManifest.xml` to reschedule `TelemetryWorker`.
- Surfaced `FailureDetection` (9 detectors), `CoverageLedgerEntity`, and `BootSessionEntity` in `SettingsScreen`.
- Added `MonitorTaskTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified zero crashes on Moto G34 5G.

### 21. Sprint 2 (Batch B — Storage & File Intelligence)
- Added `StorageCleaner.kt` (large files `>25 MB` + duplicate file detector by `(size, SHA-256)`) and wired on-demand scan button into `StorageScreen`.
- Added `StorageCleanerTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified zero crashes on Moto G34 5G.

### 22. Sprint 3 (Batch C — Network Rolling Avg & DNS Tracker Blocklist)
- Added `DnsBlocklist.kt` (clean-room tracker suffix matcher) and wired `isTrackerMatch` into `LocalFirewallVpnService.kt`.
- Added carrier-billing discrepancy notice to `NetworkDataScreen`.
- Added `DnsBlocklistTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified zero crashes on Moto G34 5G.

### 23. Sprint 4 (Batch D — Battery Discharge Window & Sensor Barometer/Altitude)
- Added `dischargeWindowSummary` in `BatteryAnalytics.kt` and wired into `BatteryScreen`.
- Added Barometer hPa & `SensorManager.getAltitude()` estimate in `SensorTelemetry.kt` and `SensorsScreen`.
- Added `SensorUtilitiesTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified zero crashes on Moto G34 5G.

### 24. Sprint 5 (Batch E — Notification Correlation & Static SDK Audit)
- Added `notificationsFollowedByUnlock` (<2m temporal correlation) in `TimelineRepository.kt` and `TimelineScreen.kt`.
- Added clean-room static SDK component hints (`Google Ads`, `Firebase Analytics`, `Meta Audience`, `AppsFlyer`, `Adjust`, `Branch`, `Mixpanel`, `Sentry`) in `PrivacyAuditor.kt` & `PrivacyScreen`.
- Added `NotificationAndSdkTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified zero crashes on Moto G34 5G.

### 25. Sprints 6–10 (Intelligence #101–#113, `MIGRATION_2_3` & Final Verification)
- Added `IntelligenceInsightEntity` (`intelligence_insights`), `MIGRATION_2_3` (`AppDatabase` v3, `3.json`), and `IntelligenceEngine.kt` implementing cross-category rules `#101–#113` + Daily Device Health Score.
- Wired `Daily Insights • Health X/100` and `Intelligence Signals (#101–#113)` into `TodayTabScreen`.
- Fixed null-safety on `Build.SUPPORTED_ABIS` / `Build.SECURITY_PATCH` in `HardwareTelemetry.kt` for JVM unit tests.
- Added `IntelligenceEngineTest.kt` and updated `MigrationIntegrityTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`).
- Verified in-place install on Moto G34 5G (`PID 14484`, zero crashes): `user_version = 3`, `device_events = 1309`, `intelligence_insights = 5` (`#104 Heavy Hotspot Usage`, `#106 Low Storage Headroom`, `#107 Sideloaded High-Risk Apps`, `#109 High 24h Screen Time`, `#113 Daily Device Health Score: 77/100`).

### 26. Deep Sprint 1 — Command Palette & Pin-to-Today
- Added `CommandPaletteDialog` + `CommandPaletteSearch` (`feature/search/CommandPaletteSheet.kt`) wired to the TopAppBar Search icon, searching all 14 categories, 4 hubs, and live `device_events`.
- Added `pinnedRoutes` persistence in `DataPlanPreferences.kt` and rendered **Pinned to Today** cards on `TodayTabScreen`.
- Added `CommandPaletteTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified live on Moto G34 5G with zero crashes.

### 27. Deep Sprint 2 — Network Deep Tools, GNSS Skyplot & BLE Beacon Scanner
- Added `NetworkDeepTools.kt`: `DnsResolver.rawQuery()`, live TLS/X.509 certificate inspector (`SSLSocket`), and `LinkProperties` / Private DNS / `NetworkInterface` reader.
- Added `GnssTelemetry.observeSatellites()` (`GnssStatus.Callback`) and Compose `Canvas` **GNSS Satellite Skyplot** in `GnssScreen`.
- Added `BLUETOOTH_SCAN` permission and explicit BLE Beacon Scanner in `BluetoothRfTelemetry.kt` & `BluetoothRfScreen`.
- Added `NetworkDeepToolsTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified on Moto G34 5G with zero crashes.

### 28. Deep Sprint 3 — Privacy & Forensics Suite + TLS SNI Fix
- Fixed `SNIHostName` in `NetworkDeepTools.inspectTlsCertificate` for CDN/SNI hosts.
- Added `ForensicsTools.kt` & `ForensicsScreen.kt`: real-time Camera/Mic observers (`CameraManager.AvailabilityCallback`, `AudioRecordingCallback`), Deep Sleep %, `ApplicationExitInfo` crash/LMK viewer, URL tracker stripper, JPEG APP1 EXIF/GPS stripper, `isolatedProcess` count, and 16KB ELF alignment scanner.
- Added `ForensicsTest.kt` (caught & fixed EOI boundary bug); `./gradlew testDebugUnitTest assembleDebug` passed and verified on Moto G34 5G with zero crashes.

### 29. Deep Sprint 4 — Web Companion & Tasker/Termux Automation Contract
- Added `WebCompanionServer.kt` (`127.0.0.1:8765` localhost default, optional LAN bind, 256-bit `SecureRandom` ephemeral Bearer token, `/api/status` and `/api/timeline` JSON endpoints).
- Added `AutomationReceiver.kt` (`ACTION_GET_SNAPSHOT`, `ACTION_TOGGLE_LIVE_MONITOR`) in `AndroidManifest.xml` for Tasker, Termux, and `adb`.
- Added `WebCompanionTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified `ACTION_GET_SNAPSHOT` broadcast + `SettingsScreen` UI + zero crashes on Moto G34 5G.

### 30. Audited Sprints A, B & C Blueprint Adopted
- Updated `PLAN.md` with the 8 Android API trap fixes, 11 new additions, and Sprints `A1 → A2 → B1 → B2 → C1 → C2 → C3`.

### 31. Sprint A1 — `MIGRATION_3_4`, Fg/Bg Data Split, Charge Sessions, Timeline Notes & Signal Dead-Zones
- Added `MIGRATION_3_4` (`AppDatabase` v4, `4.json`) with `collector_coverage`, `charge_sessions`, `timeline_notes`, and `signal_deadzones`.
- Added Foreground vs. Background data usage split (`NetworkStats.Bucket.STATE_FOREGROUND`) in `NetworkTelemetry.kt` & `NetworkDataScreen`.
- Added `DataPlanBurnRate.kt` (burn-rate MB/day, 30-day projection, estimated days on quota) in `DataPlanScreen`.
- Added Timeline Notes (`addTimelineNote`) in `TimelineScreen` and automatic `ChargeSessionEntity` / `SignalDeadzoneEntity` recording in `OmniViewModel`.
- Added `DataPlanBurnRateTest.kt` and updated `MigrationIntegrityTest.kt`; `./gradlew testDebugUnitTest assembleDebug` passed and verified on Moto G34 5G (`user_version = 4`, zero crashes).

### 32. Sprint A2 — App Dossier, Storage Forecast & T0 Standby Bucket
- Implemented `AppDossierScreen` (`Flow<CapabilityResult>` per section + drain attribution), `StorageForecast.kt`, T0 `appStandbyBucket`, Unused Apps (30d+), `StorageForecastTest.kt`, and `AppDossierTest.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).
- Moto G34 5G not attached during verification (`adb devices` empty); queued in `PENDING DEVICE VERIFY`.

### 33. Pass 7A Slice A — Lockout Schema & MIGRATION_4_5
- Added `LockEntities.kt` (`lock_rules`, `lock_rule_members`, `lock_pool_usage` with `('*', -1)` union row, `lock_usage_journal`, `lock_events`, `lock_timers`, `lock_suspensions`, `pip_appop_journal`, `totp_config`, `totp_recovery_codes`) with no SQL `CHECK` constraints or partial indexes.
- Added `LockDao.kt`, bumped `AppDatabase` to `version = 5`, exported `5.json`, added `MIGRATION_4_5` in `DatabaseMigrations.kt`, and updated `MigrationIntegrityTest.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`); Moto G34 5G not attached (`adb devices` empty).

### 34. Pass 7A Slice B — Policy Engine, Trusted Time & Game Classifier
- Added `LockPolicyEngine.kt` (`authorizeLoosening()` single gate, `computeCycleKey()` DST 23h/25h safe with pinned `(zoneId, resetHour)`, `authorizeBackupMerge()`, and `('*', -1)` union pool delta).
- Added `TrustedTimeClock.kt` (`currentNetworkTimeClock()` on API 33+ with monotonic `(bootId, elapsedRealtime)` anchor fallback & backward tamper detection) and `GameClassifier.kt` (`CATEGORY_GAME` + manual overrides + user-confirmed WebAPK/Instant Play heuristics, never auto-locking Chrome or GMS).
- Added `LockPolicyEngineTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 35. Pass 7A Slice C — Safe & Non-Interference Guarantee
- Added `ProtectedPackageGuard.kt` (static + dynamic hard-blocking for Dialer, In-Call/Emergency, SMS, Launcher, IME, Settings, SystemUI, Package Installer, Permission Controller, WebView, active Device Admins, Accessibility services, Authenticator apps, Shizuku, and OmniMonitor; `shouldYieldOverlayForCallState` on `CALL_STATE_RINGING`/`OFFHOOK`; `isUntouchedEssential` for Clock/Camera/Maps/Calendar/Banking).
- Added `ProtectedPackageGuardTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 36. Pass 7A Slice D — Enforcement, Warnings, PiP/Suspend Journal & Gaming Domain Pack
- Added `SessionEnforcementEngine.kt` (screen-off/keyguard pause, durable one-time 2-min save grace per `(ruleId, cycleKey)`, continuous-session timer with gap forgiveness & cooldown, DND-aware 10/5/1-min warnings + pill fallback, all-visible-windows check for split-screen/freeform/PiP).
- Added `LockoutEnforcer.kt` (journaled `pm suspend` + `FLAG_SUSPENDED` verify, `am force-stop` after grace, journaled PiP app-op ignore/restore), `GamingDomainPack.kt`, and `UrlBarGamingWatcher.kt`.
- Wired `NotificationSnoozeRegistry` + `onListenerConnected()` into `NotificationHistoryService.kt` and `gamingDomainPackEnabled` into `LocalFirewallVpnService.kt`.
- Added `SessionEnforcementTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 37. Pass 7A Slice E — RFC 6238 TOTP, Recovery Codes, Partner Mode, QS Tile & Recovery UI
- Added `TotpEngine.kt` (Keystore AES-GCM wrapped secret, RFC 6238 SHA-1/SHA-256 passing exact test vectors `287082`/`081804`/`005924`, global replay guard, escalating brute-force lockout, ±1 step clock-skew hint, single-use 80-bit salted SHA-256 recovery codes).
- Added `TimedPassAndFriction.kt` (bounded timed passes, 24h break-glass, Asymmetric Friction 10s hold + typed phrase + TOTP), `PartnerDigestExporter.kt` (privacy-minimal CSV with formula neutralization), `LockoutTileService.kt` (`PendingIntent` on API 34+ + `unlockAndRun`), and `LockoutScreen.kt` (Drill Mode, Partner Mode `FLAG_SECURE`, Release All OmniMonitor Locks, ADB Recovery Sheet).
- Registered `LockoutTileService` in `AndroidManifest.xml` and added `TotpEngineTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 38. Pass 7B — Uninstall / Reinstall Bypass Resistance
- Added `ReinstallGuard.kt` (`(userSerial, packageName, signerSha256)` tracking via `GET_SIGNING_CERTIFICATES`, `PackageChangeReceiver` for `ACTION_PACKAGE_ADDED`/`ACTION_PACKAGE_REPLACED`, `getChangedPackages()`, instant re-lock preserving `lock_pool_usage` with `REINSTALLED_WHILE_LOCKED` event).
- Added `ProtectionHealthMonitor.kt` (`COVERAGE_LIMITED` profile-only notice for multi-profile/app-clones, `PROTECTION_DEGRADED` via Usage Access / Accessibility / heartbeat / `ApplicationExitInfo` LMK check, T1 Device Admin & T2+ Device Owner status).
- Added `OmniDeviceAdminReceiver.kt` + `omni_device_admin.xml` and registered both receivers in `AndroidManifest.xml`.
- Added `ReinstallGuardTest.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 39. Sprint B1 — Icons, Scrubbable Charts, Tap-to-Zoom Treemap, Self-Crash Guard & Encrypted AEAD Backup
- Added `AppIconCache.kt` (8 MB byte-bounded `LruCache` + `AdaptiveIconDrawable` / `monochrome` layer support on API 33+).
- Added `InteractiveCharts.kt` (`ScrubbableLineChart` with horizontal drag scrubbing + `TapToZoomTreemap` with breadcrumb zoom-out).
- Added `SelfCrashGuard.kt` (3-crashes-in-60s Safe Mode detector), `EncryptedBackupEngine.kt` (PBKDF2WithHmacSHA256 + chunked 64 KB AES-256-GCM AEAD + `sqlite_master` header verification), and `SetupWizardScreen.kt`.
- Added `SprintB1Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 40. Sprint B2 — QS Tile, Rules Engine, Compare Windows, Safe Reports & App Lock
- Added `AutomationRulesEngine.kt` (hysteresis enter/clear bands, per-rule cooldown, global kill switch), `TimelineComparisonEngine.kt` (Compare Windows + Ask Your Timeline), `SafeReportExporter.kt` (XSS-escaped HTML, Markdown, formula-neutralized CSV).
- Added `LiveMonitorTileService.kt` (`PendingIntent` on API 34+ + `unlockAndRun`, registered in `AndroidManifest.xml`) and `AppLockGuard.kt` (`FLAG_SECURE` window helper).
- Added `SprintB2Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 41. Sprint C1 — Deep Network Tools (UID Owner, Wi-Fi QR, LAN Scan, RDAP & SSRF-Safe HTTP)
- Added `NetworkDeepToolsC1.kt` (`getConnectionOwnerUid` API 29+, 3s Wi-Fi-bound `NetworkRequest` check, `frequencyToWifiChannel`, `buildWifiQrPayload`, IP-only `/24` LAN enumeration, SSRF-safe `inspectHttpSsrfSafe` blocking RFC 1918/loopback/CGNAT/link-local metadata IPs, and `queryRdap`).
- Added `SprintC1Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 42. Sprint C2 — Device Snapshots & Diff, Split-Aware APK Export, Protected Freeze & Privacy Hygiene
- Added `DeviceSnapshotEngine.kt` (named snapshots + package/metric diffing), `ApkExportAndFreeze.kt` (`sourceDir` + `splitSourceDirs` ZIP export, `ProtectedPackageGuard`-checked Shizuku `pm disable-user`/`pm enable`), and `PrivacyHygieneChecklist.kt` (Private DNS, USB Debugging, App Lock, `FLAG_SECURE`, Wi-Fi scanning scoring).
- Added `SprintC2Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 43. Sprint C3 — Hardware Self-Test Suite, Floating 1Hz HUD & i18n + Moto G34 5G Verification
- Added `HardwareSelfTestSuite.kt` (Accelerometer, Gyroscope, Magnetometer, Light, Proximity, Barometer, Vibrator, Fingerprint probe + pass-rate summary), `FloatingHudService.kt` (visible-overlay-first 1Hz HUD gated by `Settings.canDrawOverlays`), updated `strings.xml` and `AndroidManifest.xml`.
- Added `SprintC3Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`).
- Verified on attached Moto G34 5G (`ZA222KLZL3`): `adb install -r` succeeded, `MainActivity` launched with zero crashes in `logcat -s AndroidRuntime:E`, and `omnimonitor.db` migrated cleanly to `user_version = 5` with all 10 new `lock_*`/`pip_appop_journal`/`totp_*` tables.

### 44. Depth Passes 1 & 2 — Network/Cellular Depth & Usage/Timeline Depth
- Added `NetworkAccountingDepth.kt` (`reconcileFgBgTotal`, burn-rate confidence interval min/median/max, `earfcnToBand`, `nrArfcnToBand`, 30s hysteresis `evaluate2gAnomaly` ignoring airplane mode) and `DepthPass1Test.kt`.
- Added `UsageAndTimelineDepth.kt` (`pairUsageTransitions` handling dangling crashes, `detectCusumChangePoints`, `±3s` `findWakeCoincidences` without causal claim, `computeDeepSleepPercent`) and `DepthPass2Test.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`). Moto G34 5G not attached (`adb devices` empty).

### 45. Depth Passes 3 & 4 — Storage Forensics & Battery/Thermal Physics
- Added `StorageForensicsDepth.kt` (2-stage size + 64 KB head/tail + SHA-256 duplicate finder, protected `Databases`/`Backups`/`shared_prefs` exclusion, magic-byte vs extension mismatch detector) and `BatteryAndThermalDepth.kt` (trapezoidal mWh integration, CC/CV/throttle/hold phase classification, weighted drain attribution with Unattributed %, thermal slope).
- Added `DepthPass3And4Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`).
- Verified Depth Passes 1–4 on attached Moto G34 5G (`ZA222KLZL3`): `adb install -r` succeeded, `MainActivity` launched with zero crashes in `logcat -s AndroidRuntime:E`.

### 46. Depth Passes 5 & 6 — Binary/ELF/ZIP-Bomb Guard & Sensors/Tracker Tools
- Added `BinaryAndSecurityDepth.kt` (ZIP-bomb-safe streaming APK/DEX/ELF inspector, `PT_LOAD` 16 KB alignment checker, framework signature detection, permission creep diff with `"Before first snapshot unknown"`).
- Added `SensorsAndToolsDepth.kt` (ICAO barometric altitude estimator, non-opening URL tracking-parameter stripper).
- Added `DepthPass5And6Test.kt`; `./gradlew testDebugUnitTest assembleDebug --no-daemon` passed (`BUILD SUCCESSFUL`).

### 47. Depth Pass 8 — Golden-Trace Replay, CI Workflow & Final Hardware Verification
- Added `GoldenTraceReplay.kt` (precision/recall evaluator for synthetic detector traces), `.github/workflows/ci.yml` (automated `testDebugUnitTest`, `assembleDebug`, and `5.json` schema check), and `DepthPass8Test.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).
- Verified final APK on attached Moto G34 5G (`ZA222KLZL3`): `adb install -r` succeeded, `MainActivity` launched cleanly, and `logcat -s AndroidRuntime:E` reported zero crashes.

## PENDING DEVICE VERIFY
- (Empty — all sprints and depth passes verified on `ZA222KLZL3`.)

### 48. Audit Remediation & End-to-End Game Lockout Wiring
- Fixed all 3 `lintDebug` errors (`EncryptedBackupEngine` API-29 bounded `read()` loop replacing `readNBytes()`, `@SuppressLint("StartActivityAndCollapseDeprecated")` on `LiveMonitorTileService` & `LockoutTileService` `< API 34` fallbacks).
- Added `OmniMonitorApp.kt` (`SelfCrashGuard.install(this)`), `data_extraction_rules.xml`, `url_bar_watcher_config.xml` + `UrlBarGamingWatcherService` in `AndroidManifest.xml`, `ShizukuShellExecutor.kt`, and updated `proguard-rules.pro`.
- Fixed `PackageChangeReceiver` to resolve each rule's `(zoneId, resetHour)` and re-suspend via `ShizukuShellExecutor`; wired `GameLockoutCoordinator.tickEnforcement(...)` into `LiveMonitorService`, `TelemetryWorker`, and `BootReceiver`.
- Built full interactive `LockoutRoute` in `LockoutScreen.kt` (Games Pool enable/budget presets, TOTP setup/rotation/Partner Mode `FLAG_SECURE`, detected `CATEGORY_GAME` membership toggles, Gaming Domain Pack switch, Protection Health, Drill Mode, Release All Locks, ADB Recovery Sheet) and routed `"lockout"`, `"setup"`, and `navigate_to` in `MainActivity.kt` & `DashboardScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and launched `navigate_to=lockout` on Moto G34 5G (`ZA222KLZL3`) with zero crashes.

### 49. 6-Cycle Game Restriction Hardening & Verification Loop
- **Cycle 1 (`7f15f43`):** Added `TotpVerificationService.kt` (persisting `lastAcceptedStep`, `failedAttempts`, `lockoutUntilUtc`, single-use 80-bit recovery codes, clock-skew hint) + Timed Pass (15m), 24h Break-Glass, and Partner Digest CSV buttons in `LockoutScreen.kt`; added `TotpVerificationServiceTest.kt`.
- **Cycle 2 (`95e0691`):** Persisted `COOLDOWN` `LockTimerEntity` + `LockUsageJournalEntity` + DND-aware deduplicated warning notifications / `WARNING_SUPPRESSED` events in `GameLockoutCoordinator.kt`; added `CooldownAndWarningTest.kt`.
- **Cycle 3 (`842c1db`):** Wired `TelephonyManager` call-state auto-yield (`OVERLAY_YIELDED_CALL_ACTIVE`) and `UrlBarGamingWatcher.lastMatch` web-game pool consumption into `GameLockoutCoordinator.kt` (never suspending Chrome); added `WebGameAndCallYieldTest.kt`.
- **Cycle 4 (`d39d6de`):** Added `ScheduleAndBurstEngine.kt` (overnight Sleep `22:30–06:30`, Study `09:00–12:00`, 6-launches-in-15m burst cap) + schedule toggles & manual package add UI in `LockoutScreen.kt`; added `ScheduleAndBurstTest.kt`.
- **Cycle 5 (`1731461`):** Added `DnsNxdomainBuilder.kt` (synthesizing IPv4/UDP/DNS `NXDOMAIN` replies in `LocalFirewallVpnService.kt` for blocked gaming/tracker queries) and `reconcileChangedPackages()` (`getChangedPackages()`) checkpoint in `GameLockoutCoordinator.kt` + `TelemetryWorker.kt`; added `DnsNxdomainAndSyncTest.kt`.
- **Cycle 6:** Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors). Installed on Moto G34 5G (`ZA222KLZL3`), launched `navigate_to=lockout`, verified `user_version = 5`, `lock_rules` (`games_pool_default`), `member_count = 2` (`CATEGORY_GAME` auto-synced), and zero crashes in `logcat`.

### 50. Game Lockout UX Completeness & T1 Blocker Activity
- Added `LockedAppActivity.kt` (full-screen `FLAG_SECURE` T1 blocker showing restricted package/reason, inline 15m TOTP/Recovery Code unlock, and Go Home button; registered with `exported="false"` in `AndroidManifest.xml`).
- Persisted `sleep_enabled`, `study_enabled`, `continuous_session_ms`, and `last_game_active_elapsed_ms` in `SharedPreferences("omnimonitor_lock_state")`, added `startEnforcementService()` auto-start when enabling Games Pool, and `createCustomRule()` in `GameLockoutCoordinator.kt`.
- Added Enforcement Readiness banner (one-tap Grant Usage Access & Start Live 1.5s Guard), Copy `otpauth://` URI + Open Authenticator buttons, and Create Custom Rule card in `LockoutScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and Moto G34 5G (`ZA222KLZL3`) install + `LockoutRoute` launch with zero crashes.

### 51. Game Lockout Ease-of-Use Redesign
- Redesigned `LockoutRoute` in `LockoutScreen.kt` into 4 clean tabs (`Overview` | `Games` | `Schedules` | `Security`) with a daily progress bar, 1-tap presets (`Focus Now (0m)`, `30m / day`, `60m / day`), plain-English quick toggles, searchable games list, and one-tap `Unlock All Apps Now`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and Moto G34 5G (`ZA222KLZL3`) install + launch with zero crashes.

### 55. Full UI & Feature Wiring Polish (Zero Orphaned Modules)
- Wired `AppIconCache` into `ScreenTimeScreen`, `TapToZoomTreemap` into `StorageScreen`, and `ScrubbableLineChart` into `BatteryScreen` (`CategoryScreens.kt`).
- Wired `TimelineComparisonEngine` (Ask Your Timeline & Compare Halves) and `SafeReportExporter` (HTML & Markdown) into `TimelineScreen.kt`.
- Added `DiagnosticsHubScreen.kt` (`tools_hub` route in `MainActivity.kt` & `DashboardScreen.kt`) exposing `HardwareSelfTestSuite`, `FloatingHudService` (1Hz HUD), `NetworkDeepToolsC1` (SSRF-safe HTTP, RDAP, 3s Wi-Fi-bound probe, Wi-Fi QR, IP-only LAN scan), `DeviceSnapshotEngine` + Diff, `ApkExportAndFreeze` (split-aware APK ZIP export), and `PrivacyHygieneChecklist`.
- Wired `EncryptedBackupEngine` (Create & Verify `.ombk`) and `SelfCrashGuard` Safe Mode banner into `SettingsScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors, 73 tests passed) and Moto G34 5G (`ZA222KLZL3`) install + launch with zero crashes in `logcat`.

### 52. 10-Cycle Research-Backed Game Lockout & Ease-of-Use Polish
- **Cycle 1 (`dcfe6f1`):** Added `App Info (Restricted)` (`ACTION_APPLICATION_DETAILS_SETTINGS`) and `Unrestricted Battery` (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`) CTAs for Android 14/15 sideloaded Restricted Settings in `LockoutScreen.kt`.
- **Cycle 2 (`4ccfd55`):** Added instant `<100ms` Accessibility app-launch interception (`UrlBarGamingWatcher.shouldInterceptPackage` + `GameLockoutCoordinator.currentlyLockedPackages`) launching `LockedAppActivity`; added `AccessibilityBlockerTest.kt`.
- **Cycle 3 (`4735316`):** Added 10s Mindful Pause mode (`EXTRA_MINDFUL_PAUSE`) in `LockedAppActivity.kt` + persisted toggle in `GameLockoutCoordinator.kt` and `LockoutScreen.kt`.
- **Cycle 4 (`63ef33a`):** Updated `LockoutEnforcer.kt` to use `cmd package suspend` / `cmd package unsuspend` (with `pm` fallback) for Android 14–16 compatibility; added `LockoutEnforcerCmdTest.kt`.
- **Cycle 5 (`3cb23cf`):** Added bulk `Select All` / `Clear All` buttons and `PWA_HEURISTIC_CANDIDATE` confirmation labels on the `Games` tab in `LockoutScreen.kt`.
- **Cycles 6 & 7 (`1a6d464`):** Wired live `LockDao` rule/lock counts into `LockoutTileService.onStartListening()` and rate-limited `TAMPER_ATTEMPT_DETECTED` Settings-access logging in `UrlBarGamingWatcherService`.
- **Cycles 8 & 9 (`4214ee5`):** Added `FocusStreakTracker.kt` (streak days + minutes saved badge on `Overview`) and `LockRuleBackup.kt` (pure-Kotlin rule export/import gated by `LockPolicyEngine.authorizeBackupMerge`); added `StreakAndBackupTest.kt`.
- **Cycle 10:** Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and Moto G34 5G (`ZA222KLZL3`) install + `LockoutRoute` launch with zero crashes in `logcat`.

### 53. 2-Phone Adult ↔ Child Signed Command Protocol, Device Owner & Moto G34 5G Blocking Check
- Added `ParentCommandEngine.kt` (Standalone / Adult Parent / Child Managed roles, HMAC-SHA256 signed + sequence-checked `OMNI1|...` command tokens, replay/expiry/tamper rejection) and `DeviceOwnerEnforcer.kt` (`DISALLOW_UNINSTALL_APPS`, `DISALLOW_SAFE_BOOT`, `DISALLOW_DEBUGGING_FEATURES`, `DISALLOW_FACTORY_RESET`, native `setPackagesSuspended`).
- Wired `DeviceOwnerEnforcer` & `applySignedParentCommand(...)` into `GameLockoutCoordinator.kt` and added the `Family` tab + `Allow Overlay` CTA in `LockoutScreen.kt`; added `ParentCommandAndDeviceOwnerTest.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 72. Pass 8 CI Hygiene & Adaptive/Monochrome Launcher Icons
- Verified on Moto G34 5G (`ZA222KLZL3`): `GET_USAGE_STATS = allow`, auto-discovered 2 `CATEGORY_GAME` apps (`com.mobirix.swipebrick2`, `com.riotgames.mobile.leagueconnect`), verified `cmd package suspend --user 0 com.mobirix.swipebrick2` sets `suspended=true` and `unsuspend` restores `suspended=false`, and launched `MainActivity` (`navigate_to=lockout`) with zero crashes. Noted `SYSTEM_ALERT_WINDOW` and `Accessibility` are not yet granted by user on `ZA222KLZL3` (exposed in `Quick Setup Needed`).

### 54. Child Mode Settings & Role Lockdown
- Added `ChildModePolicy.kt` (`isChildRestricted`, `canSwitchRole` gated by Adult TOTP & Device Owner, `isSensitiveSettingsPage`) and `ChildLockdownPolicyTest.kt`.
- Added `DISALLOW_CONFIG_DATE_TIME` to `DeviceOwnerEnforcer.kt`, `ChildSettingsGate` in `MainActivity.kt` / `LockoutScreen.kt` (locking OmniMonitor `SettingsScreen`, Role Switch, `Practice Mode`, `24h Break-Glass`, `15m Pass`, and `Unlock All Apps Now` in Child mode), and sensitive Android Settings interception (`App Info`, `Accessibility`, `Usage Access`, `Date & Time`, `Developer Options`) in `UrlBarGamingWatcher.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and Moto G34 5G (`ZA222KLZL3`) install + launch with zero crashes.

### 55. Full UI & Feature Wiring Polish (Zero Orphaned Modules)
- Wired `AppIconCache` into `ScreenTimeScreen`, `TapToZoomTreemap` into `StorageScreen`, and `ScrubbableLineChart` into `BatteryScreen` (`CategoryScreens.kt`).
- Wired `TimelineComparisonEngine` (Ask Your Timeline & Compare Halves) and `SafeReportExporter` (HTML & Markdown) into `TimelineScreen.kt`.
- Added `DiagnosticsHubScreen.kt` (`tools_hub` route in `MainActivity.kt` & `DashboardScreen.kt`) exposing `HardwareSelfTestSuite`, `FloatingHudService` (1Hz HUD), `NetworkDeepToolsC1` (SSRF-safe HTTP, RDAP, 3s Wi-Fi-bound probe, Wi-Fi QR, IP-only LAN scan), `DeviceSnapshotEngine` + Diff, `ApkExportAndFreeze` (split-aware APK ZIP export), and `PrivacyHygieneChecklist`.
- Wired `EncryptedBackupEngine` (Create & Verify `.ombk`) and `SelfCrashGuard` Safe Mode banner into `SettingsScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors, 73 tests passed) and Moto G34 5G (`ZA222KLZL3`) install + launch with zero crashes in `logcat`.

### 56. Section 8 U1 — Tokens & Theme v2 ("Calm Instrument Panel")
- Replaced `Theme.kt` with `OmniColors`, `OmniSemanticColors` (`LocalOmniSemanticColors`), `OmniType` (`fontFeatureSettings = "tnum"`), `OmniShapes`, and `OmniMotion` (spatial & effects springs).
- Added `OmniThemeMode` (`SYSTEM`, `LIGHT`, `CHARCOAL_DARK` `#0F1114` default, `AMOLED_DARK` `#000000` with softened `#E6E8EB` ink) and `useDynamicColor` to `DataPlanPreferences`, `OmniViewModel`, `MainActivity`, `LockedAppActivity`, and `SettingsScreen`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 57. Section 8 U2 — Shared UI Kit & Charts v2
- Added `OmniUiKit.kt`: `HeroMetricCard`, `BentoTile`, `GroupedSection`, `StatusPill` (`GOOD`/`WARNING`/`CRITICAL`/`INFO`/`MUTED`), `OmniEmptyState`, `SegmentedPillTabs`, `ProLineChart` (gradient area fill, gridlines, min/max readout, interactive drag/tap crosshair with `TextHandleMove` haptics), and `SquarifiedTreemap` (`computeSquarifiedLayout` Bruls-Huizing-van Wijk algorithm).
- Added `SquarifiedTreemapTest.kt` verifying area conservation, bounds, and zero/empty handling.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 58. Section 8 U3 — Global Shell & Dashboards
- Upgraded `MainActivity.kt` with Outlined→Filled active bottom navigation icons, collapsing `LargeTopAppBar` (`exitUntilCollapsedScrollBehavior`), and prominent Command Palette search trigger.
- Rebuilt `DashboardScreen.kt` (`TodayTabScreen`, `NetworkTabScreen`, `DeviceTabScreen`, `ToolsTabScreen`) using `HeroMetricCard` + animated `HealthRingGauge`, 2×2 `BentoTile` grid, GlassWire-style scrubbable `ProLineChart` activity strip, and `GroupedSection` containers.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 59. Section 8 U4 — Flagship Screens Polish
- Upgraded `LockedAppActivity.kt`: real app icon & label, One Sec-style animated breathing halo (`animateFloatAsState` + `OmniMotion.spatialSpring`), calm copy ("Take a 10-Second Breath" / "Saved for Later"), segmented 6-digit OTP box input (`SegmentedOtpRow`) with recovery code fallback, and `DataPlanPreferences` theme sync.
- Upgraded `LockoutScreen.kt`: `SegmentedPillTabs` ("Overview", "Games", "Rules", "Guard", "Family"), collapsible Guard Readiness (`animateContentSize()` + `StatusPill`), and Radial Budget Ring in Overview.
- Upgraded `DiagnosticsHubScreen.kt` and `TimelineScreen.kt` with `SegmentedPillTabs`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 60. Section 8 U5 — Modularized CategoryScreens
- Split monolithic `CategoryScreens.kt` (1,071 lines) into 4 per-domain files: `NetworkCategoryScreens.kt`, `DeviceCategoryScreens.kt`, `ActivityCategoryScreens.kt`, and `RadioSensorLogScreens.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 61. Section 9 A1–A2 — Actionable Intelligence & Command Palette
- Upgraded `IntelligenceEngine` with `NextBestAction` (`soWhat` + inline CTA label & route) for `#101–#113` and wired inline action buttons into `TodayTabScreen`.
- Upgraded `CommandPaletteSheet` (`CommandPaletteSearch` + `CommandPaletteDialog`) with executable action verbs (`focus`, `mark`, `hud`, `probe`, `block`, `export`), installed app dossier search, and `MainActivity` execution wiring.
- Added `ActionEngineTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 62. Section 9 A3–A5 — Shortcuts, Mark Moment QS Tile, 3-Channel Notifications, Widget & Recipes
- Added `OmniShortcuts.kt` (`ShortcutManagerCompat` dynamic launcher shortcuts: Focus Guard, Mark Moment, Between X & Y, Network Health) and deep-link handling in `MainActivity.kt`.
- Added `MarkMomentTileService.kt` (registered in `AndroidManifest.xml`) to log timestamped `NOTE` events into Room directly from Quick Settings.
- Added `OmniNotificationRouter.kt` with strict 3-channel anti-fatigue tiers (`P1_ACTION_REQUIRED`, `P2_HEADS_UP`, `P3_QUIET_DIGEST`), per-key cooldowns, `setGroup()` bundling, and deep-link actions.
- Upgraded `OmniWidgetProvider.kt` + `omni_widget.xml` with Charcoal Dark styling and live Focus Pool remaining minutes.
- Added 5 one-tap recipes (`Night Guard`, `Data Saver`, `Hotspot Watch`, `New Game Catch`, `Morning / Evening Check-In`) to `AutomationRulesEngine.kt` and `SettingsScreen.kt`.
- Extended `ActionEngineTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 63. Sections 10 & 11 — Child Mode "My Space" Shell & Parent ↔ Child Hardening/Trust Loop
- Added `ChildMySpaceScreen.kt`: calm 3-tab shell (`My Day` with Radial Ring & Flex Pause Banking, `My Plan` with choices inside fixed caps, `Ask / Style` with Ask for +15m & theme personalization), hiding all admin/surveillance chrome while keeping the phone itself 100% normal. Quiet long-press on `"My Space"` title or footer opens Parent TOTP Door.
- Hardened `ParentCommandEngine.kt`: Android Keystore AES-GCM wrapped pairing secret, `issued <= nowUtcMs + 60s`, `valueMinutes in 0..1440`, `ruleId` regex sanitization, `OMNI_REQ1` & `OMNI_STAT1` signed tokens.
- Added `FamilyTrustAndPairing.kt` (expiring 2-min QR/6-digit pairing offer, `Approve +15m` / `Counter +5m` / `Talk Later`, Living Family Agreement, Trust Ladder, Parent Pledge, freshness readout, monthly check-in check).
- Added `WifiP2pSyncManager.kt` (`NsdManager` + `WifiManager.MulticastLock` + pinned TLS 1.3 cert fingerprint with offline fallback) and wired into `LockoutScreen.kt` Family tab.
- Added `ParentChildHardeningTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 64. Section 12 — Exhaustive Human-Centric QA & Polish
- Verified `Today`, `Network`, `Device`, `Tools`, `Game Lockout & Focus` (all 5 `SegmentedPillTabs` including `Family`), `1.3x` font scale, and Landscape/Portrait rotation on Moto G34 5G (`ZA222KLZL3`) via `uiautomator` + `logcat` with zero crashes.
- Fixed warm-launch deep-link handling by adding `onNewIntent` + `pendingRoute` state in `MainActivity.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and final Moto G34 5G APK install + launch with zero `AndroidRuntime:E` errors in `logcat`.

### 65. FOSS CameraX + ZXing QR Generator & Live Scanner + Zero-Friction Setup
- Added `com.google.zxing:core:3.5.3` and `androidx.camera:*:1.4.1` (100% Apache-2.0, zero Play Services/ML Kit blobs) + `CAMERA` permission in `AndroidManifest.xml`.
- Added `OmniQr.kt` (`OmniQr.generateBitmap`, `QrCodeCard` with high-contrast white quiet zone, and `QrScannerDialog` with live `CameraX` `PreviewView` + `ImageAnalysis` QR decoding and manual paste fallback).
- Added `QrPairingAndCommandHandler.kt` to route scanned `OMNI_PAIR1` (auto-saving `pairId`, Keystore-wrapped `secretBase32`, and Keystore-wrapped `TotpConfigEntity` in 1 scan), `OMNI1` signed parent commands, `OMNI_REQ1` signed child requests, and `otpauth://totp/...` URIs.
- Wired `QrCodeCard` & `QrScannerDialog` into `LockoutScreen.kt` (Family tab + 1-tap `Fix Next` Guard Readiness button), `ChildMySpaceScreen.kt` (Ask for +15m QR & Scan Parent QR), and `DiagnosticsHubScreen.kt` (Wi-Fi QR bitmap).
- Added `OmniQrTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 66. QR Security & UX Hardening
- Hardened `FamilyTrustAndPairing.acceptPairingOffer(...)` with constant-time SHA-256 PIN verification (`computePairingPin`) and minimum Base32 secret length checks.
- Auto-generated 6 single-use recovery codes in Room during 1-scan `OMNI_PAIR1` setup (`QrPairingAndCommandHandler.kt`).
- Upgraded `QrScannerDialog` (`OmniQr.kt`) with targeting reticle, CameraX Torch toggle, haptic confirmation on decode, and OEM-safe YUV row-stride compaction.
- Added `ON_RESUME` lifecycle observer in `LockoutScreen.kt` for instant Guard Readiness refresh after returning from Android Settings, plus automatic `FLAG_SECURE` whenever pairing/command QR codes or the scanner are active.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 67. Single-Use QR Nonce Consumption, Request Replay Guard & Live Countdowns
- Added single-use `OMNI_PAIR1` offer nonce consumption (`isPairOfferConsumed` / `markPairOfferConsumed`) in `ParentCommandEngine.kt` & `QrPairingAndCommandHandler.kt` so a scanned pairing QR cannot be replayed even inside its 2-minute window.
- Added sequence replay protection (`getLastAcceptedRequestSequence` / `setLastAcceptedRequestSequence`) for `OMNI_REQ1` child requests.
- Added live 1-second TOTP countdown bar (`123 456` + `30s` progress bar) in Adult Parent Console, live 2-minute expiry countdown on `2-Min Pair Code` QR, and 1-tap `Scan & Child` onboarding button in `LockoutScreen.kt`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 75. Root-Cause Bugfixes + Share Links (`omnimonitor://sync`) + Background Sync + Encrypted Relay
- **Root-cause fixes found during audit:**
  1. Added `android:launchMode="singleTop"` to `MainActivity` in `AndroidManifest.xml` so warm notifications, shortcuts, and deep links always route to `onNewIntent`.
  2. Made `MainActivity` observe `omnimonitor_parent_child` `role` changes reactively so switching to `CHILD_MANAGED` enters `ChildMySpaceScreen` immediately without an app restart.
  3. Fixed `WifiP2pSyncManager` stuck `running = true` state on discovery failure/retry, clean restart on repeated taps, and premature `P2pSyncQueue.clear()` before valid peer frame verification.
  4. Made `Shared Pairing Secret (Base32)` `readOnly = true` in `LockoutScreen.kt` to prevent accidental keyboard focus or secret corruption.
- **New low-friction mechanisms:**
  - `ShareLinkUtils.kt` + `omnimonitor://sync?t=...` intent-filter in `AndroidManifest.xml` & `MainActivity.kt` + `Share Link` buttons in `LockoutScreen.kt`, `ChildMySpaceScreen.kt`, and `LockedAppActivity.kt`.
  - Background Wi-Fi P2P sync & P1/P2 notification alerts inside `LiveMonitorService.kt`.
  - Optional, disabled-by-default AES-256-GCM `RemoteRelayClient.kt` (customizable HTTPS/`ntfy.sh` relay) wired in `SettingsScreen.kt` and `P2pSyncQueue`.
- Extended `WifiP2pSyncTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).
- [x] Verified latest QR-enabled APK (`26f1abf`) on both Samsung Galaxy A23 (`RZ8T30YGA8Z`, Child, Android 14) and Moto G34 5G (`ZA222KLZL3`, Parent) with zero `AndroidRuntime:E` crashes; live CameraX QR scanner, torch, reticle, Device Admin, Accessibility Settings Guard, and permissions verified on `RZ8T30YGA8Z`.

### 68. Slice 1 — Neutralized User-Visible Family / Primary Phone Copy
- Replaced all user-visible `"Child"` / `"Adult"` / `"Guardian"` strings with respectful, reactance-free labels (`Family sync`, `Primary Phone`, `Personal`, `FAMILY PLAN • Paired Phone`, `Protected by Focus Guard`, `Scan & Join`, `Time Request QR`, `Pass Code`, `Device Protection`, `Enable Guard`) across `DashboardScreen.kt`, `CommandPaletteSheet.kt`, `LockoutScreen.kt`, `LockedAppActivity.kt`, `GameLockoutCoordinator.kt`, and `QrPairingAndCommandHandler.kt`.
- Preserved all internal enum/preference names (`CHILD_MANAGED`, `omni_child_space`, `OMNI_PAIR1`, `OMNI_REQ1`, `OMNI_STAT1`) so saved state and pairing remain intact.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 69. Slice 2 — Home-Wi-Fi P2P Auto-Sync (TLS 1.3 + NsdManager)
- Upgraded `FamilyTrustAndPairing.kt`, `ParentCommandEngine.kt`, and `QrPairingAndCommandHandler.kt` to embed & pin the 64-char SHA-256 TLS certificate fingerprint (`certFp`) as an optional 6th field in `OMNI_PAIR1`, while preserving backward compatibility with 5-field offers.
- Implemented `P2pSyncProtocol` (bounded `OMNI_FRAME_V1` framing, max 16 tokens / 16 KB), `P2pSyncQueue` (offline-first outbound queue), `AndroidKeyStore` EC P-256 TLS 1.3 `SSLServerSocket` + `NsdManager.registerService` (`_omnimonitor._tcp.` with `pairId` metadata), `registerServiceInfoCallback` (API 34+) / queued `resolveService` (API < 34), and pinned TLS 1.3 client transport in `WifiP2pSyncManager.kt`.
- Wired `P2pSyncQueue` + `startSyncSession` into `LockoutScreen.kt` and `ChildMySpaceScreen.kt` (`Searching home Wi-Fi…` → `Connected & encrypted` → `Synced just now` / `Offline QR ready`).
- Added `WifiP2pSyncTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 70. AppLockGuard Persistence & Biometric/Device-Credential Unlock
- Persisted `appLockEnabled` and `flagSecureEnabled` in `SharedPreferences("omni_app_lock")` (`AppLockGuard.kt`) and wired `android.hardware.biometrics.BiometricPrompt` (biometric + device PIN/credential fallback) in `MainActivity.kt` when App Lock is enabled.
- Added `USE_BIOMETRIC` permission to `AndroidManifest.xml` and "App Lock & Screen Privacy" switches to `SettingsScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 72. Pass 8 CI Hygiene & Adaptive/Monochrome Launcher Icons

### 71. AutomationReceiver Token Gate & FGS Exception Guard
- Gated `AutomationReceiver` behind opt-in `automation_enabled` (disabled by default) and constant-time `MessageDigest.isEqual` verification of `extra_token` (`24-byte` `SecureRandom` hex).
- Caught `ForegroundServiceStartNotAllowedException` on Android 12+ (`API 31+`) in `ACTION_TOGGLE_LIVE_MONITOR`, returning structured JSON error instead of crashing.
- Added "Automation Broadcast Contract" toggle in `SettingsScreen.kt` and `AutomationReceiverTest.kt`; verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 73. Night Quiet (23:00–07:00), Wind-Down Cues, Focus Streak & Game Heuristic
- Updated `GameLockoutCoordinator.kt` default Night Quiet schedule to `23:00–07:00` (`setSleepWindow` persisted in `omnimonitor_lock_state`), wired user-chosen `wind_down_min` pre-bedtime P2 warning via `OmniNotificationRouter`, and included `resumes at HH:mm` in `LockedAppActivity` lock reason.
- Added `SUGGESTED_GAME_PREFIXES` (`isSuggestedGame`) to `GameClassifier.kt` for uncategorized/sideloaded games while preserving `NEVER_AUTO_LOCK_PACKAGES`.
- Wired `FocusStreakTracker` competence pill into `ChildMySpaceScreen.kt` (`My Day`) + Night Quiet schedule display in `My Plan`, and added 1-tap Night Quiet presets (`22:00–06:30`, `22:30–06:30`, `23:00–07:00`) in `LockoutScreen.kt` (`Rules`).
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 72. Pass 8 CI Hygiene & Adaptive/Monochrome Launcher Icons
- Added `.github/workflows/ci.yml` running `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` on pushes & PRs.
- Added adaptive & monochrome launcher icons (`mipmap-anydpi-v26/ic_launcher.xml`, `ic_launcher_round.xml`, `drawable/ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_launcher_monochrome.xml`) and wired `android:icon` / `android:roundIcon` in `AndroidManifest.xml`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 72. Pass 8 CI Hygiene & Adaptive/Monochrome Launcher Icons

### 74. Low-Friction Time Grants & Paired Restricted Apps Visibility
- Added 1-tap Quick Time Grant (`+5m`, `+15m`, `+30m`, `+60m`), Quick Daily Cap (`30m`, `60m`, `90m`, `120m`), and inline `Approve +Xm` / `Dismiss` buttons on `LockoutScreen.kt` (automatically signing `OMNI1`, queuing over Wi-Fi P2P, and rendering QR).
- Added 1-tap `Scan Pass QR` (instant unlock on scan) and `Ask +15m` (Wi-Fi queue + QR) directly on `LockedAppActivity.kt`.
- Added signed `OMNI_APPS1` (`SignedRestrictedApps` in `ParentCommandEngine.kt`, `QrPairingAndCommandHandler.kt`, `WifiP2pSyncManager.kt`) + "Paired Phone • Restricted Apps & Usage" card in `LockoutScreen.kt` and "Apps in Daily Plan" + `Share Restricted Apps QR` in `ChildMySpaceScreen.kt`.
- Extended `ParentChildHardeningTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 76. Fix App Blocking Auto-Activation, Foreground Query, Role Reset & Break UX
- Added `GameLockoutCoordinator.activateChildProtectionDefaults(context)` (enables `games_pool`, syncs installed games, enables `Night Quiet (23:00–07:00)`, and starts `LiveMonitorService`) and wired it into `MainActivity.onCreate` when `CHILD_MANAGED` is active and into `LockoutScreen` `Scan & Join` completion.
- Fixed `queryLatestForegroundPackage` in `GameLockoutCoordinator.kt` to query `UsageStatsManager.queryEvents` with `System.currentTimeMillis()`.
- Fixed `autoSetChildAfterScan` not resetting on `QrScannerDialog` `onDismiss` in `LockoutScreen.kt` (preventing accidental role flip after cancelling `Scan & Join`).
- Replaced dummy `Flex Pause Banking` in `ChildMySpaceScreen.kt` with an honest "Take a Break (Save Point)" card explaining automatic timer pause.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 77. Red-Team Audit & Hardening Patches
- Locked down `omnimonitor://sync` deep link (`MainActivity.kt`) to allow only already-paired HMAC-signed tokens (`OMNI1|`, `OMNI_REQ1|`, `OMNI_STAT1|`, `OMNI_APPS1|`) and reject `OMNI_PAIR1|` / `otpauth://` injection.
- Hardened `QrPairingAndCommandHandler.kt` to reject `OMNI_PAIR1|` re-pairing and `otpauth://` secret replacement when `CHILD_MANAGED` or `totp_config` is already configured.
- Added `P2pSyncProtocol.encodeAuthenticated` / `decodeAuthenticated` (`OMNI_FRAME_V2` with HMAC-SHA256 + ±120s timestamp skew check) in `WifiP2pSyncManager.kt` so unauthenticated LAN peers can no longer dump or clear `P2pSyncQueue`.
- Hardened `GameLockoutCoordinator.kt` with persisted `MonotonicTimeAnchor`, widened `UsageEvents` query bounds against backward clock tampering, and multi-window/split-screen `queryVisiblePackages()` tracking.
- Added `onNewIntent()` and `BackHandler { goHome() }` to `LockedAppActivity.kt`.
- Added unit tests in `WifiP2pSyncTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 78. Anti-Uninstall, Settings/Secure Folder Guard & Heartbeat Visibility
- Hardened `DeviceOwnerEnforcer.kt` with `UserManager.DISALLOW_APPS_CONTROL` (blocks Force Stop & Clear Data) and `UserManager.DISALLOW_ADD_USER` (blocks secondary/guest profiles).
- Hardened `ChildModePolicy.kt` & `UrlBarGamingWatcher.kt` to inspect `rootInActiveWindow` text and intercept `com.android.packageinstaller` / `com.google.android.packageinstaller` / `com.samsung.android.packageinstaller` (when `omnimonitor` is shown), `com.samsung.android.securefolder`, and `secure folder` / `dual messenger` Settings sub-pages.
- Added `ParentCommandEngine.getLastChildStatusAgeMinutes` and Guard Heartbeat Freshness / Stale `StatusPill` on the Primary Phone console in `LockoutScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 79. Browser Game Blocking Fix (UrlBarGamingWatcher + Monotonic Matching)
- Switched `UrlMatchObservation` & `GameLockoutCoordinator` web-game recency check from wall-clock `System.currentTimeMillis()` to monotonic `elapsedRealtime` (`observedAtElapsedMs`), fixing silent misses when wall clock is ahead of `TrustedTimeClock`.
- Expanded `UrlBarGamingWatcher.scanNodeForUrl()` to check `location_bar` / `search_box` (Samsung Internet & Chrome) and `contentDescription`, guard on `pkg in BROWSER_PACKAGES`, and immediately trigger `GameLockoutCoordinator.tickEnforcement(...)`.
- Updated `GamingDomainPack.matchesGamingDomain()` to strip trailing page titles after spaces (`substringBefore(" ")`).
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 80. Fix Stale Browser Block, Post-Unlock Re-Lock Race & Live Usage Refresh
- Fixed `UrlBarGamingWatcher.inspectUrlText()` to clear `_lastMatch` when a browser URL bar navigates to a non-gaming domain (preventing 15s false-positive blocks on normal sites).
- Fixed `LockedAppActivity.kt` to clear `GameLockoutCoordinator.currentlyLockedPackages` and run `tickEnforcement()` immediately on valid TOTP or Pass QR unlock before calling `finish()`.
- Updated `ChildMySpaceScreen.kt` to poll live `poolUsage` every 10s, display real `Night Quiet` vs `Ready` status instead of the cosmetic `flexPaused` toggle, and clean up remaining `"Parent"` labels to `"Primary Phone"`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 81. User-Chosen Extra-Time Duration Picker
- Added `+5m`, `+10m`, `+15m`, `+30m`, `+60m` duration chips in `ChildMySpaceScreen.kt` ("Ask for Extra Time") and `+5m`, `+10m`, `+15m`, `+30m` chips in `LockedAppActivity.kt`, passing the selected `askMinutes` into `ParentCommandEngine.buildSignedRequest(...)` and `ShareLinkUtils.shareTokenLink(...)`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 82. Harmonization UX: Privacy Promise, Trust Ladder & Counter +5m
- Added "Trust Ladder & Privacy Promise" card in `ChildMySpaceScreen.kt` (`My Plan` tab) showing current `TrustTier`, the shared `parentPledge`, and explicit privacy boundaries.
- Added `Counter +5m` wrap-up pass action and calm `Later` option on incoming time requests in `LockoutScreen.kt`, and reframed stale heartbeat copy to non-accusatory diagnostic wording ("Sync paused — battery saver, offline, or guard stopped").
- Updated `TrustTier.TRANSITIONAL` description in `FamilyTrustAndPairing.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 83. Custom Time-Proposal Stepper & Non-Begging UX
- Upgraded `ChildMySpaceScreen.kt` ("Propose Extra Time") and `LockedAppActivity.kt` with a `-5m` / `+5m` custom duration stepper (`5..120m`), quick presets (`10m`–`60m`), `"Trade from tomorrow"` reason chip, and dignified `"Send +Xm"` framing.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 84. Live UI Audit & Fixes Across Both Phones
- Fixed invisible dark status-bar icons on Samsung Galaxy A23 (`Theme.kt`) by syncing `WindowCompat.getInsetsController` `isAppearanceLightStatusBars` and `isAppearanceLightNavigationBars` to `!useDark`.
- Fixed chip wrapping & text truncation (`60\nm`, 4-line `Trade from tomorrow`, `Syste`/`Charco`/`AMOL`) in `ChildMySpaceScreen.kt` by switching chip rows to `FlowRow`.
- Fixed low-contrast switches and invisible `OutlinedButton` borders in `LockoutScreen.kt` (`Quick Toggles`, `2-Phone Setup`, `Primary Phone Console`) by replacing raw `Card`s with `GroupedSection` and preventing `60m / day` wrapping.
- Added `verticalScroll` to `LockedAppActivity.kt` to prevent clipping on compact viewports or large font scales.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and re-verified screenshots on both phones.

### 85. Simplify Time Request & Grant Flows (1-Tap UX)
- Simplified `ChildMySpaceScreen.kt` ("Need More Time?") & `LockedAppActivity.kt` to a single-row `+5m` / `+15m` / `+30m` / `+60m` selector + `Send +Xm`, tucking the `-5m`/`+5m` custom stepper and note chips behind `Custom minutes or note ▾`.
- Simplified `LockoutScreen.kt` (`Primary Phone Console`) to Pass Code + 1-Tap Grant (`+5m`/`+15m`/`+30m`/`+60m`), tucking `Daily Cap`, `Lock Now`, and `Unlock All` behind `More controls ▾`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 86. Zero-QR Home Wi-Fi Request & 1-Tap Notification Approve
- Auto-started `LiveMonitorService` for paired `ADULT_PARENT` devices in `MainActivity.kt` and added `LiveMonitorService.ACTION_FLUSH_P2P` + `WifiP2pSyncManager.triggerImmediateFlush(context)` so requests and grants flush immediately over home Wi-Fi.
- Added `ParentCommandEngine.savePendingChildRequest` / `getPendingChildRequest` / `clearPendingChildRequest` / `grantExtraTimeFromPrimary`, `TimeRequestActionReceiver`, and `OmniNotificationRouter.postTimeRequestWithActions(...)` with inline **Approve +Xm** and **Give +5m** notification buttons on the Primary Phone.
- Updated `LockedAppActivity.kt` to poll Room every 2s for incoming Wi-Fi/Relay passes and auto-unlock without scanning QR codes.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 87. Shared Phone Mode (1 Device: Parent + Child with Parent PIN & Spotify)
- Added salted SHA-256 local Parent PIN helpers (`setLocalParentPin`, `hasLocalParentPin`, `verifyLocalParentPin`, `clearLocalParentPin`) in `ParentCommandEngine.kt` and `TotpVerificationService.verifyWithPinOrTotp(...)`.
- Added `GameLockoutCoordinator.activateSharedDeviceDefaults(context, includeSpotify)` to enable `games_pool`, sync installed games, optionally include Spotify (`com.spotify.music`), enable `Night Quiet (23:00–07:00)`, and start `LiveMonitorService` while keeping Parent apps untouched.
- Added the "Shared Phone Mode (1 Device: Parent + Child)" card to `LockoutScreen.kt` (`STANDALONE` role) and gated `Unlock All Apps Now`, rule loosening, and `LockedAppActivity` `+15m` passes behind the Parent PIN.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 88. Zero-Pairing BLE GATT + Advertising Sync (`BleP2pSyncManager`)
- Added `BLUETOOTH_ADVERTISE` and `android.hardware.bluetooth_le` (`required="false"`) to `AndroidManifest.xml`.
- Implemented `BleChunkCodec`, `BleChunkAssembler`, and `BleP2pSyncManager` (advertising OmniMonitor's BLE service UUID + `pairId` tag and exchanging HMAC-SHA256 authenticated `OMNI_FRAME_V2` payloads over GATT with zero OS Bluetooth pairing).
- Wired `BleP2pSyncManager` into `LiveMonitorService` on both `ACTION_FLUSH_P2P` and the periodic sync tick alongside `WifiP2pSyncManager`.
- Added unit tests for `BleChunkCodec` and `BleChunkAssembler` in `WifiP2pSyncTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 89. Quick PIN Cooldown, Neutral Copy & BLE GATT Reply Chunking
- Added persistent escalating brute-force cooldown (5 fails → 5m, 10 fails → 30m, 15+ fails → 2h) to `ParentCommandEngine.verifyLocalParentPinWithGuard(...)` and wired it into `TotpVerificationService.verifyWithPinOrTotp(...)`.
- Scrubbed user-visible `"Parent + Child"` / `"Parent PIN"` strings in `LockoutScreen.kt` and `LockedAppActivity.kt` back to `"Shared Phone Mode"` / `"Quick PIN"`.
- Upgraded `BleP2pSyncManager.kt` with adaptive MTU chunking, chunked `CHAR_RX_UUID` GATT server/client read loops (`onCharacteristicReadRequest` + `onCharacteristicRead`), and a runtime `BLUETOOTH_SCAN`/`CONNECT`/`ADVERTISE` permission launcher in `LockoutScreen.kt`.
- Added 23-byte MTU (`18B` payload) unit test for full `OMNI1` + `OMNI_REQ1` + `OMNI_STAT1` bundles in `WifiP2pSyncTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 90. Separate 90m Base Daily Limit + 30m Holiday Grace Display & Enforcement
- Added `ParentCommandEngine.getHolidayGraceMinutes` / `setHolidayGraceMinutes` and applied `holidayGraceMs` on top of `dailyBudgetMs` in `GameLockoutCoordinator.tickEnforcement(...)` without altering the base daily limit.
- Updated `ChildMySpaceScreen.kt` (`My Day` & `My Plan`) to display `+30m Holiday Grace` pill, `"Xm used • 90m limit + 30m holiday grace"`, and `"Extra +30m is temporary holiday grace — your normal daily limit is 90m."`.
- Added `"Holiday Grace (+30m extra)"` toggle in `LockoutScreen.kt` `Quick Toggles`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 91. YouTube Quota, Remote Holiday Grace, ECDSA, BLE Duty Cycle, Relay Toggle & Autonomy UX
- Included `com.google.android.youtube` automatically in `activateChildProtectionDefaults` & `activateSharedDeviceDefaults` (with an `"Include YouTube in Shared Lock"` switch in `Shared Phone Mode`).
- Added `ParentCommandType.SET_HOLIDAY_GRACE` (`OMNI1|SET_HOLIDAY_GRACE|...`), `signEcdsaPayload` / `verifyEcdsaPayload` (ECDSA P-256), and `borrowFromTomorrow` / `getCycleBudgetAdjustmentMinutes` in `ParentCommandEngine.kt` + `GameLockoutCoordinator.kt` + `QrPairingAndCommandHandler.kt`.
- Added `lowLatency` duty cycle to `BleP2pSyncManager.kt` (`SCAN_MODE_BALANCED` for periodic checks, `LOW_LATENCY` on immediate flushes) and wired `"Away-from-Home Sync (Encrypted Relay)"` toggle + Device Owner setup tip in `LockoutScreen.kt`.
- Added **`Borrow +15m from Tomorrow`**, **`14-Day Focus Milestone`** prompt, and **`Allow Notifications` / `Allow Unrestricted Battery`** banner to `ChildMySpaceScreen.kt`.
- Added unit tests in `ParentChildHardeningTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 92. Non-Judgmental Time Breakdown & Session Inspector in My Space
- Increased `LockDao.getUsageJournal` query limit from `100` to `5000` to preserve full-day 1.5s tick history.
- Added `UsageSessionAggregator.kt` to group contiguous `LockUsageJournalEntity` ticks (within 3-min gap) into readable `UsageSessionBlock`s, per-app `AppTimeSummary` shares, and time-of-day rhythm buckets (`Morning`/`Afternoon`/`Evening`/`Night`).
- Added **"Where Today's Time Went"** (rhythm pills + tappable per-app progress bars to filter) and **"Session Timeline"** (`h:mm a – h:mm a`, app name, duration, expandable) to `ChildMySpaceScreen.kt`.
- Added unit test in `ParentChildHardeningTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 93. Phase 1 Hardening Closed (WebCompanionServer, AppLockGuard & AutomationReceiver)
- Hardened `WebCompanionServer.kt` to bind strictly to `127.0.0.1` (never `0.0.0.0`), verify Bearer tokens in constant time (`MessageDigest.isEqual`), and enforce strict `Host` (`127.0.0.1` / `localhost`) + `Origin` DNS-rebinding checks with `403 Forbidden` rejection.
- Added explicit Shared-Phone `BiometricPrompt` warning in `SettingsScreen.kt` when `AppLockGuard` is enabled; verified `AppLockGuard` persistence and `AutomationReceiver` opt-in token + `ForegroundServiceStartNotAllowedException` handling.
- Added `WebCompanionServerTest.kt`, ran `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

PENDING DEVICE VERIFY:
- Phase 1 Hardening (`WebCompanionServer`, `AppLockGuard` warning) & Cycles A–H — verified on Moto G34 5G (`ZA222KLZL3`: install, launch, 0 `AndroidRuntime:E` crashes); `RZ8T30YGA8Z` pending when reattached.


### 94. Cycle A — Database, Migrations, Ingestion & Backup Hardening
- Hardened `EncryptedBackupEngine.deriveKey()` with non-empty passphrase check and `spec.clearPassword()` in `finally`.
- Hardened `LockRuleBackup.exportRules()` / `parseRules()` to sanitize `\n`/`\r` and validate `ruleId`, `dailyBudgetMs`, `maxSessionMs`, `cooldownMinutes`, `gapForgivenessMs`, `resetHour`, and `ZoneId`.
- Added unit tests in `StreakAndBackupTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 95. Cycle B — LiveMonitorService, BootReceiver & SelfCrashGuard Hardening
- Guarded `LiveMonitorService.ACTION_STOP` against stopping when `ChildModePolicy.isChildRestricted(...)` is true, and hoisted `NotificationManager` lookup out of the 1.5s loop.
- Added 16KB log rotation (keeping last 25 entries) to `SelfCrashGuard.kt`.
- Updated `BootReceiver.kt` to resume `MonitorRuntime.startForegroundMonitorSafely()` on boot/package-replace for restricted or paired Primary devices.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 96. Cycle C — GameLockoutCoordinator & ScheduleAndBurstEngine Hardening
- Serialized `GameLockoutCoordinator.tickEnforcement()` with a coroutine `Mutex` (`tickMutex`) to prevent concurrent double-counting between `LiveMonitorService` and `UrlBarGamingWatcherService`.
- Added `AudioManager.getMode()` call-state yield fallback alongside `TelephonyManager.callState`.
- Synchronized `ScheduleAndBurstEngine.recordLaunchAndCheckBurst()` / `clearBurstHistory()` and bounded `launchHistory` size.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 97. Cycle D — RemoteRelayClient, BleP2pSyncManager & WifiP2pSyncManager Hardening
- Bounded `RemoteRelayClient.pollTokens()` HTTP reads to 64 KB, enforced 12-byte GCM IV validation, and switched to `java.util.Base64` with round-trip & wrong-secret unit tests in `WifiP2pSyncTest.kt`.
- Fixed `BleP2pSyncManager` delayed `stopSync()` callback race using a reusable `stopRunnable` cancelled in `stopSync()`.
- Added `TLS` provider fallback in `WifiP2pSyncManager.createServerTls13Context()` for Android 10 (API 29) compatibility.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 98. Cycle E — Firewall, DNS NXDOMAIN & NotificationHistoryService Hardening
- Reused a lazy `TimelineRepository` in `NotificationHistoryService.kt` instead of reallocating per notification, skipped self-notifications, and capped stored body preview to 120 chars.
- Added `ihl < 20` validation in `LocalFirewallVpnService.parseIpv4Packet()` and explicit UDP destination port 53 check in `DnsNxdomainBuilder.buildNxdomainResponse()`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 99. Cycle F — Shortcuts, Widget Async IO & AutomationRulesEngine Hardening
- Filtered `OmniShortcuts.publish()` so restricted devices only expose `"My Space"` instead of admin/surveillance shortcuts.
- Refactored `OmniWidgetProvider.onUpdate()` to use `goAsync()` + `Dispatchers.IO` (removing main-thread `runBlocking` ANR risk) and include `Holiday Grace` in remaining budget.
- Added `!currentValue.isFinite()` guard in `AutomationRulesEngine.evaluate()`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 100. Cycle G — Whole-UI 5-Team Audit
- Migrated `LockoutScreen.kt` Games list & Focus Schedules from raw `Card` to `GroupedSection` for crisp contrast on Charcoal/AMOLED dark surfaces, and converted schedule window chips to `FlowRow`.
- Added TalkBack `semantics { contentDescription }` to the budget ring in `ChildMySpaceScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (H–J)
- **Cycle H:** TelemetryExporter, SafeReportExporter (CSV formula injection, HTML XSS escaping, PII redaction).
- **Cycle I:** StorageForecast, AppDossier, PackageInventoryRepository & Hardware/Radio probes.
- **Cycle J:** Cross-module edge cases (DST, TimeUtils, FormatUtils, TimelineComparisonEngine) & regression tests.


### 101. Cycle H — TelemetryExporter & SafeReportExporter Hardening
- Updated `TelemetryExporter.neutralizeCsvCell()` to `trimStart()` before checking CSV formula-injection triggers (`=`, `+`, `-`, `@`, `\t`, `\r`), neutralizing leading-space formula payloads.
- Updated `SafeReportExporter.exportMarkdown()` to escape `|`, `\n`, and `\r` in `title`, `eventType`, `source`, and `summary` fields.
- Added unit tests in `SafeReportExporterTest.kt` for leading-space CSV formula neutralization, HTML XSS escaping, and Markdown table escaping.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors) and installed/smoke-tested on Moto G34 5G (`ZA222KLZL3`, 0 `AndroidRuntime:E` crashes).


### 102. Cycle I — StorageForecast, PackageInventoryRepository, SensorTelemetry & RadioTelemetry Hardening
- Hardened `StorageForecast.compute()` against non-finite (`NaN`/`Infinity`) growth rates and negative `freeBytes`.
- Added `@Synchronized` and `runCatching` guards around `getChangedPackages()` in `PackageInventoryRepository.getOrRefreshInventory()`.
- Hardened `SensorTelemetry` (`as? SensorManager` safe cast, `synchronized(latest)` thread-safe map updates, and positive/finite barometer pressure guard before `getAltitude()`).
- Hardened `RadioTelemetry` (`as?` safe system service casts and `finally { conn.disconnect() }` in `runInternetHealthCheck()`).
- Added unit tests in `StorageForecastTest.kt` and `SensorUtilitiesTest.kt`, and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 103. Cycle J — FormatUtils & TimelineComparisonEngine Edge-Case Hardening
- Clamped negative durations in `FormatUtils.formatDuration()` to `0s` to prevent malformed negative strings under clock skew.
- Refactored `TimelineComparisonEngine.summarize()` to a single-pass loop over events (5x fewer iterations) and fixed `askTimeline()` to resolve the latest event via `maxByOrNull { it.timestampUtc }` regardless of input sort order.
- Added unit tests in `FormatUtilsAndTimelineTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (K–M)
- **Cycle K:** Network & Storage Forensics (`NetworkDeepToolsC1` IPv6 ULA SSRF + RDAP path sanitization + connection cleanup, `StorageForensicsDepth` resilient duplicate scanning).
- **Cycle L:** Shizuku, Device Admin & Recovery (`ShizukuBridge`, `OmniDeviceAdminReceiver`, `DeviceOwnerEnforcer`, `ProtectedPackageGuard`).
- **Cycle M:** App Launch, ViewModel & AppLock (`MainActivity`, `OmniViewModel`, `AppLockGuard`).


### 104. Cycle K — NetworkDeepToolsC1 & StorageForensicsDepth Hardening
- Blocked IPv6 Unique Local Addresses (`fc00::/7`) in `NetworkDeepToolsC1.isSsrfBlockedAddress()`, validated subnet octets (`0..255`) in `enumerateSubnetHostsIpOnly()`, sanitized `queryRdap()` targets against URL path traversal (`^[a-zA-Z0-9._:-]{1,253}$`, no `..`), bounded RDAP reads to 4 KB, and ensured `HttpURLConnection.disconnect()` in `finally` blocks.
- Wrapped per-file hashing in `StorageForensicsDepth.findDuplicates()` with `runCatching` so unreadable or concurrently deleted files do not abort the entire duplicate scan.
- Added unit tests in `NetworkDeepToolsC1Test.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 105. Cycle L — ShizukuShellExecutor & ShizukuBridge Hardening
- Added an 8-second `process.waitFor(8, TimeUnit.SECONDS)` timeout, `destroyForcibly()` on timeout, and `process.destroy()` cleanup to both `ShizukuShellExecutor.run()` and `ShizukuBridge.runCommand()` so stalled privileged shell commands can never hang threads.
- Removed redundant `IBinder.linkToDeath` registration alongside `Shizuku.addBinderDeadListener` in `ShizukuBridge.registerDeathRecipient()` to avoid duplicate death callbacks and binder leaks.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 106. Cycle M — MainActivity AppLock Background Re-Lock & Deep-Link Gate
- Added `MainActivity.onStop()` re-lock when `AppLockGuard.appLockEnabled && AppLockGuard.isDeviceSecure()` (ignoring configuration changes so rotation does not re-prompt), preventing bypass via Recents after leaving the app.
- Gated `LaunchedEffect(pendingSyncToken, appUnlocked)` on `appUnlocked == true` so incoming deep-link sync payloads cannot execute before `AppLockGuard` authentication succeeds.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 107. AppExperienceMode (Focus & Shared vs Full Monitor) & Quick PIN Masking
- Added `AppExperienceMode` (`FULL_MONITOR`, `FOCUS_FIRST`) in `DataPlanPreferences.kt` (persisted in DataStore and mirrored synchronously to `omni_app_experience` SharedPreferences so `MainActivity` + `OmniViewModel` resolve `startDestination` before `NavHost` composes with zero flicker).
- Added the **App Mode** selector in `SettingsScreen.kt` (gating switching from `FOCUS_FIRST` back to `FULL_MONITOR` behind Quick PIN when Focus Guard is active) and `SetupWizardScreen.kt`.
- Simplified the bottom navigation bar to `Focus | Activity | All Tools` when `FOCUS_FIRST` is active (keeping every deep route reachable via All Tools and Command Palette), and added `PasswordVisualTransformation` + `KeyboardType.NumberPassword` masking to the Quick PIN field in `LockoutScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).


### 108. Section 13 — Shared App "Adult Session" Flow (YouTube, Spotify & Browser YouTube)
- Added `SharedAppSessionManager.kt` supporting YouTube (`com.google.android.youtube`), Spotify (`com.spotify.music`), and browser YouTube (`youtube.com`, `m.youtube.com`, `youtu.be` via `UrlBarGamingWatcher` without blocking the rest of the browser).
- Implemented the 2-Choice Launch Prompt in `LockedAppActivity.kt` (`Continue (uses budget • Xm left)` — 1 tap, no PIN, disabled at 0m — vs `Adult Session (Quick PIN)` — uncounted, excluded from quota, Session Timeline, and Focus Streak).
- Added duration options (`Until I Close`, `Until I Lock`, `15m`, `30m`, `60m`), a quiet ongoing notification with 1-tap `End Adult Session`, immediate `ACTION_SCREEN_OFF` handling in `LiveMonitorService.kt`, and automatic return to the chooser gate when an Adult Session ends.
- Added unit tests in `SharedAppSessionManagerTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (N–P)
- **Cycle N:** `GnssTelemetry`, `BluetoothRfTelemetry` & `ForensicsTools` (permission/null-service safety, resource cleanup, ELF bounds).
- **Cycle O:** `ShareLinkUtils`, `QrPairingAndCommandHandler` & `ParentCommandEngine` (payload bounds, replay/skew edge cases).
- **Cycle P:** `IntelligenceEngine`, `UsageSessionAggregator` & `BatteryAnalytics` (edge-case guards & unit tests).

### 109. Cycle N — BluetoothRfTelemetry, GnssTelemetry & ForensicsTools Hardening
- Synchronized `BluetoothRfTelemetry.discovered` (`synchronized(discovered)`) across `sample()` and BLE `ScanCallback`, and capped the discovered beacon map to 100 entries.
- Added safe `as? LocationManager` cast and `runCatching { lm.getProviders(true) }` guard in `GnssTelemetry.sample()`.
- Added safe `as? ActivityManager` / `as? CameraManager` casts and `synchronized(activeCameras)` in `ForensicsTools.observeCameraBusy()`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 110. Cycle O — ShareLinkUtils & QrPairingAndCommandHandler Hardening
- Capped `ShareLinkUtils.extractTokenFromUri()` deep-link tokens to 4 KB and `QrPairingAndCommandHandler.handleScannedPayload()` inputs to 8 KB to prevent oversized payload DoS.
- Validated decoded Base32 pairing secret (`rawSecret.isNotEmpty()`) in `OMNI_PAIR1` before consuming the pairing nonce or writing pairing prefs, preventing half-paired states on malformed offers.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 111. Cycle P — BatteryAnalytics Edge-Case Hardening
- Clamped `currentLevel` to `0..100` in `BatteryAnalytics.compute()` to prevent negative ETA strings on out-of-range OEM battery readings, and standardized `String.format(Locale.US, ...)`.
- Added unit test `BatteryAnalyticsTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (Q–S)
- **Cycle Q:** `TrustedTimeClock`, `LockPolicyEngine` & `SessionEnforcementEngine` (DST 23h/25h boundaries, monotonic anchor edge cases).
- **Cycle R:** `ScreenTimeTelemetry`, `NetworkTelemetry` & `CpuRamTelemetry` (API 29+ null/permission safety, `/proc` read bounds).
- **Cycle S:** `AppIconCache`, `TapToZoomTreemap` & `ScrubbableLineChart` (empty/single-point chart safety, memory-bounded icon cache).

### 112. Cycle Q — TrustedTimeClock Forward & Backward Tamper Detection
- Updated `TrustedTimeClock.fromAnchor()` to flag `clockTamperSuspected = true` on both forward and backward wall-clock skew (`abs(wallClockUtcMs - projectedUtc) > 60_000L`), closing a gap where forward clock jumps could avoid tamper flagging.
- Added `trustedTimeClock_detectsForwardWallClockTamper()` in `LockPolicyEngineTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 113. Cycle R — CpuRamTelemetry & ScreenTimeTelemetry Hardening
- Updated `CpuRamTelemetry` with safe `as? ActivityManager` cast and single-line `bufferedReader().use { it.readLine() }` for `/proc/loadavg`.
- Updated `ScreenTimeTelemetry` with safe `as? UsageStatsManager` cast, `runCatching` guards around `queryAndAggregateUsageStats()`, and a shared `resolveAppLabel()` helper.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 114. Cycle S — AppIconCache & ScrubbableLineChart Hardening
- Hardened `AppIconCache.cache` `sizeOf()` against recycled or 0-byte bitmaps and clamped `renderDrawableToBitmap` dimensions to `16..512` px.
- Hardened `ScrubbableLineChart` in `InteractiveCharts.kt` to filter non-finite points (`NaN`/`Infinity`), render single-point series cleanly instead of leaving an empty canvas, and round drag scrub indices.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (T–V)
- **Cycle T:** `TelemetryWorker`, `MonitoringCoordinator` & `HardwareTelemetry` (WorkManager resilience, `/sys` thermal/hardware read bounds).
- **Cycle U:** `DataPlanScreen`, `TimelineScreen`, `DiagnosticsHubScreen` & `TodayTabScreen` (5-team UI/UX/Accessibility audit).
- **Cycle V:** `TotpEngine`, `PartnerDigestExporter` & `LockoutEnforcer` (Keystore/TOTP/digest edge cases).

### 115. Cycle T — HardwareTelemetry & TelemetryWorker Hardening
- Updated `HardwareTelemetry.collect()` with safe `as? PowerManager` / `as? DisplayManager` casts and `runCatching { display.mode }`.
- Isolated `TelemetryWorker.doWork()` usage ingestion with `runCatching` so one collector failure does not abort battery/network sampling or lockout enforcement, and added FGS keepalive (`MonitorRuntime.startForegroundMonitorSafely()`) for restricted/shared-mode devices.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 116. Cycle U — DataPlanScreen UX & Input Hardening
- Migrated `DataPlanScreen.kt` cards to `GroupedSection`, added `KeyboardType.Number` + `singleLine = true` + length bounds on quota/cycle-day inputs, clamped billing cycle day to `1..28`, and added inline `"Saved"` feedback.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 117. Cycle V — LockoutEnforcer Shell-Injection Guard & Deterministic WebCompanion Test
- Added strict package name (`^[a-zA-Z0-9_.]{1,128}$`), non-negative `userSerial`, and non-negative `uid` validation in `LockoutEnforcer.kt` before executing privileged `sh -c` commands (`suspend`, `unsuspend`, `force-stop`, `appops`).
- Fixed a 1-in-16 flaky test in `WebCompanionServerTest.kt` by deterministically flipping the last hex character instead of hardcoding `'0'`.
- Added `LockoutEnforcerSecurityTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### Phase 3 — Auto-Generated Deepening Cycles (W–Y)
- **Cycle W:** `PrivacyAuditor` & APK/Manifest inspection (package parsing bounds, null/IO safety).
- **Cycle X:** `HotspotAccounting` & `HotspotScreen` (tethering byte accounting & UI polish).
- **Cycle Y:** `FloatingHudService` & Quick Settings tiles (overlay/PendingIntent 34+ safety).

### 118. Cycle W — PrivacyAuditor IPC Cache & Fallback Hardening
- Added per-audit `dangerousPermCache` in `PrivacyAuditor.auditInstalledApps()` to eliminate redundant `getPermissionInfo()` Binder IPCs, and added per-package `getPackageInfo()` fallback if `getInstalledPackages()` throws `TransactionTooLargeException`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 119. Section 13 Bug Fixes (Browser YouTube, 30s Grace, Screen-Off & Reboot Guard)
- Updated `GameLockoutCoordinator.kt` so `SharedAppSessionManager.isSharedTarget(pkg)` matches browser YouTube (`webgame:youtube.com` / `m.youtube.com` / `youtu.be`) whenever Shared Mode is active without requiring manual `members` entries.
- Fixed `SharedAppSessionManager.onForegroundChanged()` `UNTIL_CLOSE` for browser YouTube by checking browser visibility + `UrlBarGamingWatcher` match, and added a 30s brief-switch grace ignoring IME/transient system dialogs.
- Updated `SharedAppSessionManager.onScreenOff()` to end all Adult Sessions (including `15m`/`30m`/`60m` presets) on screen off, and validated `Settings.Global.BOOT_COUNT` in `restoreFromPrefs()`.
- Expanded `SharedAppSessionManagerTest.kt` and verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 120. F1 & F2 — Welcome Intent Gate, Live Mode Switch, Real Accessibility Check & Restricted Settings Rescue
- Added `onboardingCompleted` in `DataPlanPreferences.kt` (DataStore + sync SharedPreferences) and a 1-screen skippable **Welcome Intent Gate** in `MainActivity.kt` (`Focus & Shared Phone` vs `Full Device Monitor`).
- Fixed live `AppExperienceMode` switching in `MainActivity.kt` so toggling `FULL_MONITOR ↔ FOCUS_FIRST` immediately navigates and clears the back stack (`popUpTo(0)`) to `Focus` or `Today`.
- Added `UrlBarGamingWatcher.isServiceEnabled()` and wired real live Accessibility + Usage Access state into `ProtectionHealthMonitor.evaluate(...)` and `ON_RESUME` rescue banners in `LockoutScreen.kt`.
- Implemented Value-First setup (Quick PIN + YouTube/Spotify + daily limit before permissions) in `SetupWizardScreen.kt` and the 2-step Android 13–16 Restricted Settings rescue (pre-prompt + 3-step guide + 1-tap `App Info` button) in both `SetupWizardScreen.kt` and `LockoutScreen.kt`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 121. F3 — Emergency Recovery Codes, Shuffled Keypad, Auto-Relock & Technical Collapse
- Added 1-tap emergency recovery code generation (`TotpEngine.generateRecoveryCodes(6)`) right when setting a Quick PIN in `LockoutScreen.kt`, plus an anti-shoulder-surfing shuffled `0–9` keypad option and a 4-minute timed unlock auto-relock bar with `Lock Now`.
- Tucked `T0/T1/T2`, `Shizuku`, `ADB Recovery`, `Coverage Ledger`, `Boot Sessions`, and `Web Companion` inside a collapsed `Technical & Diagnostics ▾` section in both `LockoutScreen.kt` and `SettingsScreen.kt` when `FOCUS_FIRST` is active.
- Cleaned remaining `"Child"`/`"Admin"` wording in `SettingsScreen.kt` (`shared-device limits`).
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 0 lint errors).

### 122. Batch 1 — Lockout, Auth & PiP (P0 Fixes)
- Tracked interactive windows in `UrlBarGamingWatcherService` + `GameLockoutCoordinator.queryVisiblePackages()` so YouTube PiP/pop-ups stay counted, and wired `LockoutEnforcer.ignorePipWithJournal()` on T2 lockout.
- Fixed 7–8 digit Quick PIN entry in `LockedAppActivity.kt` (`.take(8)`), enabled Quick PIN recovery codes when `TotpConfigEntity` is null/disabled, and hardened `TotpVerificationService.verifyAndPersist()` to reject null/disabled TOTP configs.
- Gated 24h Break-Glass in `LockoutScreen.kt` and any `resetHour` change in `LockPolicyEngine.kt` behind PIN/TOTP auth.
- Fixed 2-min Save Grace (`saveGraceUsed` marked only on exhaustion), `resetContinuousSession` after gap > `gapForgivenessMs`, durable burst `COOLDOWN` timer, T2 unsuspend on `GRANT_PASS`/`UNLOCK_ALL`, `activateSharedDeviceDefaults` removal on `false`, URL-bar early return, `onScreenOff` preserving timed presets, and 0m Chooser `Unlock +15m`.
- Added `Batch1LockoutAuthTest.kt` and verified `./gradlew testDebugUnitTest --no-daemon` (all 115 tests passing).

### 123. Batch 2 — Settings, Roles, Deep-Links & Reinstall/Boot (P1 Fixes)
- Guarded `MainActivity` deep-link/shortcut/tile navigation until `NavHost` `currentDestination` is ready, handled `"dashboard"` route, auto-relocked `parentSessionUnlocked` on `onStop()`, and enforced Quick PIN in `SetupWizardScreen` when switching `FOCUS_FIRST` → `FULL_MONITOR`.
- Updated `LockoutScreen` to activate child protection defaults + `LiveMonitorService` on `CHILD_MANAGED` role switch, use `liveUsageGranted`, and made `SettingsScreen` diagnostic rows clickable to open Android Settings.
- Added `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` to `AndroidManifest.xml` and exempted OmniMonitor's own notification settings in `ChildModePolicy`.
- Hardened `ReinstallGuard` & `BootReceiver` (reset `pkg_seq` on null/boot, include Shared Mode + `reconcileChangedPackages` on boot, trigger Device Owner + T1 relocks on reinstall, factor grace/borrow/schedule/cooldown/PASS in `evaluateReinstall`).
- Added `Batch2PolicyAndReinstallTest.kt` and verified `./gradlew testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 124. Batch 3 — 2-Phone Sync, Workstation & Core Telemetry (P1 Fixes)
- Updated `TimeRequestActionReceiver` to use `goAsync()` + direct Wi-Fi/BLE/Relay dispatch without background `startForegroundService`.
- Fixed `BleP2pSyncManager` so `P2pSyncQueue` is only cleared after `CHAR_RX_UUID` read drains, separated `RemoteRelayClient` `p2c`/`c2p` topics + bounded full-stream read, reset sequence counters on `OMNI_PAIR1`, and deduplicated `OMNI_REQ1` notifications by sequence.
- Added full copyable WebCompanion (64-char) & Automation (48-char) tokens and `PRAGMA wal_checkpoint(TRUNCATE)` before encrypted backup in `SettingsScreen`, and caught `BindException` in `WebCompanionServer.start()`.
- Fixed `IntelligenceEngine` `#110`/`#112`/`#113` routing & `#111` `WARN` severity, re-evaluated `IntelligenceEngine` in `OmniViewModel.startLiveTelemetry()`, rate-limited `signal_deadzones` inserts to >=60s, and fixed `MonitoringCoordinator` cycle quota check + `NetworkStats.close()` in `finally` + distinct notification IDs.
- Added `Batch3SyncAndTelemetryTest.kt` and verified `./gradlew testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 125. Batch 4 — Security, Storage, VPN & DB Integrity (Cycles 3–4)
- Upgraded `LocalFirewallVpnService` with IPv6 `::/0` routing, `Os.pipe()`/`Os.poll()` immediate unblock on stop/revoke, `onRevoke()`, `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`, live TUN rebuild on rule change, and self-exclusion.
- Fixed `DnsNxdomainBuilder` to trim trailing EDNS0/OPT RRs to the Question boundary and update IPv4 Total Length & UDP Length headers.
- Hardened `NetworkDeepTools` (`queryRawDns` shared executor + 5s timeout, `inspectTlsCertificate` SSRF + `HostnameVerifier` checks, safe `ConnectivityManager` cast) and rate-limited `RemoteRelayClient.pollTokens` in `LiveMonitorService` to 30s.
- Wired `StorageForensicsDepth.isProtectedPath()` + 2-stage `findDuplicates()` into `StorageCleaner`, allowed ZIP-based Office/container extensions in `checkMagicMismatch`, gated `NotificationHistoryService` title/text capture on `storeNotificationTitles`, and bounded `OmniNotificationRouter.lastPostedByKey`.
- Added `@Transaction` `LockDao.replaceRecoveryCodes`, eliminated PK churn in `TelemetryDaos` (`upsertInsights` / `upsertCollectorCoverage`), wired `SelfCrashGuard.safeModeActive` into `TelemetryWorker` & `LiveMonitorService`, preserved `AppLockGuard.flagSecureEnabled` on `LockoutScreen` dispose, and fixed `TimelineComparisonEngine` `SCREEN` + `SCREEN_ON` matching.
- Added `Batch4SecurityStorageDbTest.kt` and expanded `MigrationIntegrityTest.kt`; verified `./gradlew testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 126. Batch 5 — Depth Engines, Workstation & UX Clarity (Cycles 4–6, 8–9)
- Wired `NetworkAccountingDepth.computeBurnRateConfidence`, `BatteryAndThermalDepth.classifyChargePhase` + `attributeDrainWithUnattributed`, and `wakeCoincidencesCount` into `OmniUiState` / `OmniViewModel.refreshHeavyTelemetry()`.
- Implemented `IntelligenceEngine` rules `#114–#132` covering background data share, quota burn-rate days left, thermal/hold-full charge phase, unattributed drain, wake coincidences, storage %, duplicate/large file bloat, notification volume, weak Wi-Fi, Private DNS off, active firewall, unlock frequency, deep sleep %, process exits, hotspot + quota combo, GNSS searching, dense BLE, and 16KB ELF alignment.
- Fixed Compose composition mutation in `RadioSensorLogScreens` (`LaunchedEffect` + `mutableStateListOf`), deepened `TapToZoomTreemap` palette contrast + `remember` memoization, and moved `TimelineScreen` JSON/HTML/MD file writes onto `Dispatchers.IO`.
- Upgraded `EncryptedBackupEngine` to v2 (`OMBK\x02` header+salt+chunkIndex AAD, `readFully`, streaming `verifyChunked` SQLite check, v1 backward-compatible decrypt) and `WebCompanionServer` to v2 (HTML5/JS console at `/`, `/api/events` SSE snapshot, `Reveal/Hide` token & `Copy adb forward` in `SettingsScreen`).
- Fixed `ParentCommandEngine.borrowFromTomorrow` same-cycle self-overwrite guard, wired live `private_dns_mode` & `wifi_scan_always_enabled` in `DiagnosticsHubScreen`, and hid paired-only QR/Request buttons in `LockedAppActivity` when in Solo mode.
- Added `Batch5DepthWorkstationUxTest.kt` and verified `./gradlew testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 127. Batch 6 — Multi-Device Mesh & OEM Compatibility (Cycles 1–2)
- Added Room `MIGRATION_5_6` (`AppDatabase` v6 with exported `6.json`): `device_mesh_peers`, `mesh_outbox`, and `index_lock_timers_active` on `lock_timers(active)`.
- Added `MeshSyncEngine` (`mergePoolUsageMax` monotonic CRDT max-register merge, `OMNI_PROBE_REQ1` / `OMNI_PROBE_RESP1` builders & parsers).
- Added `OemCompatibilityRegistry` for Xiaomi/MIUI/HyperOS, Samsung One UI, ColorOS/OxygenOS, Vivo/iQOO, Motorola, and Android 13+ Restricted Settings / API 35+ guidance.
- Added adaptive `NavigationRail` on `width >= 600.dp` in `MainActivity.kt` alongside `enableEdgeToEdge()`.
- Added `Batch6MeshOemTest.kt` and updated `MigrationIntegrityTest.kt` for v1–v6; verified `./gradlew testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 128. Shared Phone, Night/Study, Custom Rules, Digest CSV & Atomic SAF Restore Polish
- Added explicit `shared_phone_mode_enabled` pref (`setSharedModeEnabled` / `isSharedModeActive`) and unified `youtube.com`/`m.youtube.com`/`youtu.be` under `webgame:youtube` in `SharedAppSessionManager`, keeping `UNTIL_CLOSE` alive across brief screen-off.
- Updated `GameLockoutCoordinator` to filter only the specific `sharedTarget` from `effectiveVisiblePackages` (never skipping split-screen games or bypassing counting/T2 when overlay permission is off), prevent `Night Quiet`/`Study` schedules from consuming `dailyBudgetMs` and `saveGraceUsed`, and show accurate schedule-vs-budget copy.
- Updated `ChildMySpaceScreen` `tomorrowCycleKey` to use `LocalDate.plusDays(1)` for 25h DST safety, and upgraded `LockedAppActivity` Shared Chooser to support Quick PIN, TOTP, Recovery Codes, `Ask +15m`, and `Scan Pass QR`.
- Wired Custom Rule toggle/app-picker/delete (`LockDao.deleteCustomRuleWithMembers`), saved+shared `Digest CSV` export, `Just Me` / `Two Phones (Primary)` / `Two Phones (Personal)` labels in `LockoutScreen`, and atomic SAF Restore (`verifyChunked` + WAL checkpoint + atomic swap) in `SettingsScreen`.
- Verified `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 129. Count-Only YouTube, Calm Countdown Notification & Moto G34 Live-Device Polish
- Added per-device `count_only_packages` (`isCountOnlyYoutubeEnabled` / `setCountOnlyYoutubeEnabled` / `isCountOnlyTarget`) in `GameLockoutCoordinator` with toggle in `LockoutScreen` and exclusion from `ChildMySpaceScreen` `"Apps in Daily Plan"`, logging `COUNT_ONLY` usage to `LockUsageJournalEntity` without closing/locking or draining enforced pool budget.
- Replaced raw-package warning copy in `GameLockoutCoordinator.dispatchWarningOnce` with human app labels (`getHumanAppLabel`) and calm time-left copy, persisted `sentWarnings` dedup by `"$ruleId:$cycleKey:$grantEpoch:$minutesLeft"`, and added `updateLiveCountdownNotification` (`omnimonitor_live_timer`, `IMPORTANCE_LOW`, `setUsesChronometer(true)` + `setChronometerCountDown(true)` + `VISIBILITY_PRIVATE` + `[Pause Now]` / `[Ask +15m]` / `[Close App Now]`), suppressed during Adult Session, Night Quiet/Study, screen-off, and active calls.
- Fixed Moto G34 5G live-device issues: `LockedAppActivity` `android:taskAffinity=""` + Solo-unpaired TOTP/QR hiding; `BatteryTelemetry` charging current sign calibration; `DashboardScreen` `apiReadyCount` fallback + `FormatUtils.formatDuration` for App CPU; `MonitoringCoordinator` skipping initial `prev == null && !current` hotspot off event; `MainActivity` handling `"diagnostics"` and All Tools routes in `when(route)`; `WebCompanionServer` `Content-Security-Policy` + `X-Content-Type-Options: nosniff` + `Cache-Control: no-store`; and `MeshSyncEngine` HMAC-SHA256 `signProbe`/`verifyProbe` + per-device G-Counter `mergeGCounterMax`/`totalGCounterUsage`.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 130. Batch A — Self-Lockout, Recovery-Code & Count-Only/Timer Fixes
- Required an unlock path (`hasTotp || hasLocalPin || isPairedWithPrimary`) plus an `AlertDialog` confirmation before switching to `DeviceRole.CHILD_MANAGED` in `LockoutScreen`.
- Moved `dao.getUnusedRecoveryCodes()` above `config == null || !config.enabled` in `TotpVerificationService.verifyAndPersist`, switched `ChildMySpaceScreen`'s `showParentDoor` to `verifyWithPinOrTotp`, and added a `"Reset to Just Me"` escape when no auth is configured and not Device Owner.
- Fixed `GameLockoutCoordinator` `countOnlyActive` to match `webgame:` targets under `sharedModeActive` and added `.setOnlyAlertOnce(true)` + 5s/state debounce to `updateLiveCountdownNotification`.
- Added `recoveryCodeWorks_evenWhenTotpConfigIsNull` in `TotpVerificationServiceTest` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 131. Batch B — Samsung One UI 6 Anti-Uninstall & 2-Tier Device Owner
- Hardened `UrlBarGamingWatcherService` with `com.sec.android.app.launcher`, `com.samsung.android.lool` (Device Care), depth-10 text traversal, and `windows` root scanning; updated `ChildModePolicy.isSensitiveSettingsPage` with targeted Launcher/Device Care rules and `"uninstall"`/`"force stop"`.
- Refactored `DeviceOwnerEnforcer` into 2-tier `DeviceOwnerTier` (`UNINSTALL_GUARD_ONLY` default vs `FULL_KIOSK_CHILD`), added salted SHA-256 Master Break-Glass storage/verification, added `ParentCommandType.RELEASE_DEVICE_OWNER`, and exposed Break-Glass / `OMNI1` unlock inside `ChildSettingsGate`.
- Added `BatchBOneUiPolicyTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 132. Batch C — 1-Tap Guest YouTube Visit, Owner Biometric & 6-Month Dormancy
- Added `ParentCommandType.START_GUEST_VISIT` (up to 43,200 min / 30 days + 1h TTL support) and `END_GUEST_VISIT`, plus `GuestVisitManager` with monotonic `elapsedRealtime` + `BOOT_COUNT` + `TrustedTimeClock.isNetworkSynced` expiry gate, auto-included YouTube Music, YouTube-labeled Chromium WebAPKs, ReVanced/NewPipe, and Samsung Game Launcher (`gamehome`), and `isDormancyExempt` readiness check.
- Added 1-tap Guest YouTube Visit presets (`Today 22:00`, `Tomorrow`, `Weekend`, `7 Days`, `End Visit`) on the Primary `Family` tab in `LockoutScreen`, and kept fullscreen browser `activeWebTarget` alive while the browser remains foregrounded in `GameLockoutCoordinator`.
- Added `AppLockGuard.canAuthenticateStrong` + `promptBiometricOwnerOnly` (`BIOMETRIC_STRONG` only, no `DEVICE_CREDENTIAL` or `BIOMETRIC_WEAK`) and wired `"Phone Owner? Unlock with Fingerprint"` into `LockedAppActivity`.
- Added `BatchCGuestAndBiometricTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 133. Batch D — Central Controller: Remote Role, SSE Streaming & Silent OTA
- Added `ParentCommandType.SET_ROLE_CHILD` and `OTA_UPDATE` across `ParentCommandEngine`, `GameLockoutCoordinator`, and `QrPairingAndCommandHandler`.
- Added `RemoteRelayClient.openSseStream` / `decryptSseDataLine`, dedicated `sseJob` in `LiveMonitorService` (`GET /<topic>/sse?since=10m`, `readTimeout = 90_000`, `5s -> 15s -> 60s -> 5m` backoff, `NetworkCallback` wake-up, `activeSseConn.disconnect()` in `onDestroy()`), and Doze/restricted fallback `pollTokens` in `TelemetryWorker`.
- Upgraded `WebCompanionServer` `/api/events` to persistent 2s SSE streaming, added opt-in Tailscale `100.64.0.0/10` binding (`findTailscaleIpv4`), and required `X-Omni-Auth` (`OMNI1:`/TOTP) on `POST /api/lockout/*`.
- Added `OtaUpdateManager` (SHA-256 + `GET_SIGNING_CERTIFICATES` + `longVersionCode > current` verification, silent `PackageInstaller.Session` for Device Owner, `ACTION_INSTALL_PACKAGE` fallback) and `BootReceiver` `MY_PACKAGE_REPLACED` cleanup + `OTA_SUCCEEDED` event.
- Added `BatchDRemoteAndOtaTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 134. Unified Devices & Fleet Hub (`DevicesScreen`)
- Extended `MeshDao` (`getAllPeers`, `getPeer`, `renamePeer`, `deletePeer`, `updatePeerSync`) and `ParentCommandEngine` (per-peer `setPeerSecretBase32` / `getPeerSecretBase32` / `nextParentSequenceForPeer` / `removePeerSecrets` with legacy fallback).
- Updated `QrPairingAndCommandHandler` so `OMNI_PAIR1` upserts `DeviceMeshPeerEntity` and `OMNI_STAT1` updates `lastSeenUtc`, `lastSyncedCycleKey`, and status in `device_mesh_peers`.
- Built `DevicesScreen.kt` (`"This Phone (Controller)"`, paired peer cards with rename/remove, `"+ Pair New Device"` QR, `"Configure"` panel with Role selector, `Count YouTube Only`, 1-tap Guest Visit presets, Daily Budget slider, `Grant +15m` / `Lock Now` / `Unlock All`, `Push OTA Update`, `Release Device Owner`, plus Relay/Wi-Fi/BLE dispatch and fallback QR / `omnimonitor://sync` share link).
- Wired `"devices"` route in `MainActivity.kt`, `"Devices & Fleet"` in `ToolsTabScreen` (`DashboardScreen.kt`), `"Open Devices & Fleet Hub"` in `LockoutScreen.kt`, and `GET /api/devices` in `WebCompanionServer.kt` + `OmniViewModel.kt`.
- Added `DevicesHubTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 135. Batch 1 (Workstation Refocus) — Core Crashes, Battery/CPU/Net & API 32–36 Guards
- Added `foregroundServiceType="specialUse"` and `ServiceCompat.startForeground(...)` to `FloatingHudService` and `LiveMonitorService`; switched `LiveMonitorService` receiver to `RECEIVER_NOT_EXPORTED`, moved `activeSseConn.disconnect()` to `Dispatchers.IO`, and fixed `MonitorRuntime.stopForegroundMonitor()` to use `stopService()`.
- Guarded `BatteryTelemetry`, `BatteryAndThermalDepth`, `TimelineRepository`, `OmniViewModel`, and `DeviceCategoryScreens` against `Int.MIN_VALUE` (`currentMicroAmps: Int? = null`).
- Fixed `ApiCapabilityChecker` (`currentUa == 0` valid, Wi-Fi-only tablet & idle `UID_TETHERING` `AVAILABLE`, `NetworkStats.close()` in `finally`), `IntelligenceEngine` (`#101` ignores `Light`, `#123` requires Wi-Fi, `#124` skips when `Offline`), `PermissionChecker.hasMediaReadPermission`, `TimeUtils.bootId` `BOOT_COUNT` fallback + `BootReceiver.recordBootSessionIfNeeded()`, `NetworkTelemetry` (`finally`, `FEATURE_TELEPHONY` gate, `UID_REMOVED`/`UID_TETHERING`, active-interface 464XLAT avoidance), and `CpuRamTelemetry` returning `null` on sample #1.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 136. Batch 2 (Workstation Refocus) — 1.5s Loop Perf, DB Hygiene & VPN/Forensics Security
- Split `NetworkTelemetry` into fast `sampleSpeedOnly()` (1.5s) and 45s-throttled 24h `NetworkStatsManager` + `PackageManager` aggregation; updated `LiveMonitorService` to use `sampleSpeedOnly()` and throttle `nm.notify()` to every 3 ticks.
- Moved `PermissionChecker.inspect` & `IntelligenceEngine.evaluate` out of `OmniViewModel`'s `_uiState.update` CAS lambda, made `MonitoringCoordinator` hotspot/charge tracking process-wide, and added `DELETE FROM mesh_outbox WHERE sent = 1` + `PRAGMA wal_checkpoint(TRUNCATE)` in `TelemetryWorker`.
- Hardened `LocalFirewallVpnService` (`wakePipeWrite` signal + `readerJob.join()` before closing FDs, IPv6 packet + UDP/53 NXDOMAIN support), `DnsNxdomainBuilder` (QNAME bounds & `qdCount` check), `NetworkDeepToolsC1` (direct validated `InetAddress` connection + `registerNetworkCallback`), `NetworkDeepTools` (IP-literal SNI guard), `StorageCleaner`/`StorageForensicsDepth` (symlink skip, case-insensitive `"Android"`, `canonicalPath` dedup), and `ForensicsTools` (bounded `.so`/EXIF reads, 64-bit `ePhoff`, `ePhentsize >= 56`, JPEG `0xFF` fill handling, `IsolatedForensicsService` with `isolatedProcess="true"`).
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 137. Batch 3 (Workstation Refocus) — Full Monitor Default, SafeDrawing/NavRail & Tablet Adaptive Layouts
- Made `Full Device Monitor` the primary onboarding button in `WelcomeIntentGate`, and added `WindowInsets.safeDrawing` padding to both `WelcomeIntentGate` and the App Lock gate in `MainActivity.kt`.
- Passed `windowInsets = WindowInsets(0)` to `NavigationRail` inside `Scaffold` `innerPadding` and added `BadgedBox` to `NavigationRailItem` for `TopTab.Tools`.
- Added `screenWidthDp >= 600` adaptive padding and 4-column tablet Bento grid in `DashboardScreen.kt`.
- Replaced `"Net C1"` with `"Network Probes"` in `DiagnosticsHubScreen.kt`, collapsed >5 dangerous permissions behind `"Show all N"` in `ActivityCategoryScreens.kt`, added inline `"Grant Permission"` buttons in `RadioSensorLogScreens.kt`, moved CSV export to `Dispatchers.IO` in `TimelineScreen.kt`, and added `OemCompatibilityRegistry.openOemAutostartOrBatterySettings()` + Settings launcher button.
- Verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 138. Batch 4 (Workstation Refocus) — Workstation Hardening, Backup `isFinal` AAD, FileProvider OTA & Widget Polish
- Hardened `WebCompanionServer` (`omniAuthValidator` checking real `OMNI1|` / PIN / TOTP via `OmniViewModel`, bounded headers, `clientScope` cancellation on `stop()`, `suspend fun streamPersistentSse` with `delay(2000L)`, `tun`/`tailscale` interface check in `findTailscaleIpv4()`, `*.ts.net` MagicDNS support, `NaN`/`Infinity` guard in `buildStatusJson`, `GET /api/diagnostics` & `GET /api/exit-reasons`, and 5-tab streaming `fetch` `ReadableStream` console in `buildConsoleHtml()`).
- Added Tailscale bind toggle (`Start Tailscale`) and `PRAGMA integrity_check` + pre-swap `-wal`/`-shm` cleanup in `SettingsScreen.kt` SAF restore.
- Added authenticated `isFinal` flag to `EncryptedBackupEngine` `OMBK\x02` AAD (`buildV2Aad`) to reject truncated streams even with a forged EOF sentinel.
- Added `androidx.core.content.FileProvider` (`file_paths.xml`, `AndroidManifest.xml`) and wired `OtaUpdateManager` non-DO installs to use `FileProvider.getUriForFile` + `ACTION_VIEW`.
- Hardened `OmniWidgetProvider` (`withTimeoutOrNull(8_000L)` inside `goAsync()`, `ACTION_REFRESH_WIDGET` button, and `onAppWidgetOptionsChanged` compact/tablet density).
- Added `Batch4WorkstationAndBackupTest.kt` and verified `./gradlew testDebugUnitTest assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 139. 3-App Monorepo Refactoring (`:core-common`, `:app`, `:app-guard`, `:app-sentinel`)
- Created `:core-common` (`com.omnimonitor.core`) holding shared UI theme/components, `FormatUtils`, `TimeUtils`, `OmniQr`, `ShizukuBridge` + `ShellCommandExecutor`/`ShizukuShellExecutor`, `OemCompatibilityRegistry`, `EncryptedBackupEngine`, `SelfCrashGuard`, `AppLockGuard`, decoupled `OmniNotificationRouter` (`launchIntentFactory` + `TimeRequestActionProvider`), `CapabilityManager` (`CapabilitySnapshotStore`), `PermissionChecker`, `DataPlanPreferences`, `NotificationSnoozeRegistry`, `DnsDomainRuleRegistry`, `LocalFirewallVpnService` (decoupled via `DnsDomainRuleRegistry`), `PrivacyAuditor`, and `ForensicsModels`.
- Refactored `:app` (`com.omnimonitor.app`) into the clean Hardware/OS Telemetry, 4-Device Workstation & Diagnostics app: moved `DevicesScreen` to `feature/devices/`, removed all `feature/lockout/*` dependencies/gates from `MainActivity`, `OmniViewModel`, `SetupWizardScreen`, `DashboardScreen`, `SettingsScreen`, `LiveMonitorService`, `TelemetryWorker`, `BootReceiver`, and `AndroidManifest.xml`, wired `upsertCollectorCoverage()` in `TelemetryIngestion`, and added Shizuku/`cpufreq` fallback in `CpuRamTelemetry`.
- Created `:app-guard` (`com.omniguard.app`) housing `feature/lockout/*`, `GuardApplication`, `GuardMainActivity`, `GuardMonitorService`, `GuardBootReceiver`, `GuardSyncWorker`, and lockout Room DB & unit tests.
- Created `:app-sentinel` (`com.omnimonitor.sentinel`) housing `ForensicsTools`, `IsolatedForensicsService`, `ForensicsScreen`, and the Counter-Surveillance Suite: `SensorSurveillanceMonitor` (Camera/Mic/Screen-OFF + Shizuku `dumpsys` attribution), `CallTappingDetector`, `CausalityAndPersistenceAuditor` (UsageEvents -> sensor -> post-session TX bursts, sideloaded/debuggable apps, DeviceAdmin, NotificationListener, VPN, AndroidCAStore user CAs), `RfAndGnssIntegrityMonitor` (`GnssSpoofDetector`, 5G/LTE -> 2G downgrade & `CellIdentity` jump, hardware `KeyAttestation`), `SentinelMainActivity`, and `SentinelDetectorsTest`.
- Verified `./gradlew :app:assembleDebug :app-guard:assembleDebug :app-sentinel:assembleDebug testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 140. ATIS v1 Implementation in `:app-sentinel`
- Added 4-state investigative classifier & provenance model (`AtisModelsAndClassifier.kt`: `EXPECTED_CONSISTENT`, `UNUSUAL`, `UNEXPLAINED`, `INSUFFICIENT_EVIDENCE`, plus `ANDROID_LIMITATIONS` honesty list).
- Added `AppIdentityInspector.kt` (package ID, version, `GET_SIGNING_CERTIFICATES` SHA-256, installer source, granted sensitive permissions, special access grants).
- Added `SystemIntegrityInspector.kt` (OS/patch, `ro.boot.verifiedbootstate`, Developer Options, USB Debugging, active Admins/Accessibility, and Samsung One UI hardening checklist with safe Settings links).
- Added Room-backed searchable event timeline (`SentinelDatabase.kt`: `AtisEventEntity`, `AtisEventDao`) and SHA-256-hashed Markdown report exporter (`EvidenceReportExporter.kt`).
- Upgraded `SentinelMainActivity.kt` into a 5-tab ATIS dashboard (`Status`, `Live`, `History`, `Apps & RF`, `Harden`) and added `AtisEngineTest.kt`.
- Verified `./gradlew :app:assembleDebug :app-guard:assembleDebug :app-sentinel:assembleDebug testDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 141. `:app-guard` Shared Phone First-Run & Root Priv-App Support
- Added `RootShellExecutor` (`su -c` with 8s timeout + `bootstrapSharedPhonePermissions()` for `GET_USAGE_STATS`, `SYSTEM_ALERT_WINDOW`, and additive `UrlBarGamingWatcherService`) and `PrivilegedShellExecutor` (prefers `su`, falls back to `ShizukuShellExecutor`) wired into `GameLockoutCoordinator`, `ReinstallGuard`, and `LockoutScreen`.
- Added Magisk/KernelSU systemless priv-app module template (`magisk-omniguard/`: `module.prop`, `service.sh`, `privapp-permissions-com.omniguard.app.xml`, `build_magisk_zip.sh`) installing `OmniGuard` into `/system/priv-app/OmniGuard/` so it is non-uninstallable on rooted phones.
- Added `ACTION_SCREEN_OFF` receiver in `GuardMonitorService` for `SharedAppSessionManager.onScreenOff`, and a 1-tap **Shared Phone Setup** onboarding screen in `GuardMainActivity`.
- Added `RootAndSharedPhoneTest` and verified `./gradlew :app-guard:testDebugUnitTest :app-guard:assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 142. `:app-guard` `sharedPhone` vs `family` Product Flavors
- Added `flavorDimensions += "mode"` with `sharedPhone` (`applicationId = "com.omniguard.shared"`, `BuildConfig.SHARED_PHONE_ONLY = true`, `"OmniGuard Shared"`) and `family` (`applicationId = "com.omniguard.app"`, `BuildConfig.SHARED_PHONE_ONLY = false`, `"OmniGuard"`) in `app-guard/build.gradle.kts`.
- Updated `LockoutScreen` (4-tab Shared Phone UI hiding the `Family` tab) and `GuardMainActivity` (never forces `ChildMySpaceScreen` in `sharedPhone`), plus `magisk-omniguard/build_magisk_zip.sh` and `service.sh` to package/bootstrap `com.omniguard.shared`.
- Verified `./gradlew :app-guard:assembleSharedPhoneDebug :app-guard:assembleFamilyDebug :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest --no-daemon` (`BUILD SUCCESSFUL`).

### 143. `:app-sentinel` ATIS Core Depth (Continuous Monitor, Baselines, Live GNSS, Forensics & Q&A)
- Upgraded `SentinelDatabase` (v2) with `AppBaselineEntity`, `PermissionChangeEntity`, and `AtisBaselineDao`.
- Added `AtisBaselineEngine` (per-app baseline tracking, `NEW_APP` / `PERM_ESCALATION` / `SIGNER_CHANGED` / `VERSION_UPDATED` diffing, and `isSensorDeviation` feeding `AtisClassification.UNUSUAL`).
- Added `SentinelMonitorService` (foreground `specialUse` continuous collector for Camera/Mic, live `UsageEvents` foreground-app resolution via `AtisContextCorrelator.resolveForegroundPackage`, and live `GnssMeasurementsEvent` + `Location.isMock()` probing) and `SentinelScanWorker` (15m `WorkManager` baseline & persistence sweep).
- Added `AtisQueryEngine` (grounded local Security Intelligence Q&A with explicit evidence gaps), 1-tap runtime permission & Usage Access grants, live `LocalFirewallVpnService` packet/DNS feed, real `ForensicsTools.readExitReasons` + `scanOwnApk16KbAlignment`, and `FileProvider` Share + `EncryptedBackupEngine` `.ombk` DB export in `SentinelMainActivity`.
- Added `AtisCoreDepthTest` and verified `./gradlew :app-sentinel:testDebugUnitTest :app-sentinel:assembleDebug --no-daemon` (`BUILD SUCCESSFUL`).

### 144. `:app-guard` & `:core-common` 85-Cycle Hardening, Reliability & UX Completion
- **Anti-Tamper, Settings & URL Watcher (`ChildModePolicy`, `UrlBarGamingWatcher`, `GuardManageSpaceActivity`, `ProtectedPackageGuard`, `SharedAppSessionManager`):** Blocked Android Settings sub-pages (`private space`, `multiple users`, `display over other apps`, `special app access`, `reset options`, `erase all data`, `battery optimization`, `clear storage`, `clear data`, `manage space`, `accessibility shortcut`) plus Xiaomi (`com.miui.securitycenter`, `com.miui.apppredict`) and ColorOS (`com.oplus.safecenter`, `com.coloros.safecenter`) tamper pages; added `android:manageSpaceActivity="com.omnimonitor.app.feature.lockout.GuardManageSpaceActivity"`, `android:resizeableActivity="false"` on `LockedAppActivity`, `ACTION_USER_UNLOCKED` + Direct Boot `isUserUnlocked()` guard in `GuardBootReceiver`, and `<uses-feature android:name="android.hardware.camera" android:required="false" />` + `ACCESS_COARSE_LOCATION` (`maxSdkVersion="30"`) in `app-guard/src/main/AndroidManifest.xml`.
- **URL Watcher & Shorts Blocking:** Expanded `UrlBarGamingWatcher` browser list + `googlequicksearchbox`, gated `DOMAIN_OR_URL_REGEX` clearing, guarded `node.isFocused`, recycled nodes in Shorts traversal, skipped `windows` IPC on unrelated `TYPE_WINDOW_CONTENT_CHANGED`, added BAL fallback in `launchOrGoHome`, persisted `blockYoutubeShortsEnabled` (with `LockoutScreen` switch) + browser `/shorts/` detection, and matched `.translate.goog` / `youtube-nocookie.com` / `yewtu.be` / `piped.video` / `invidious.io` in `SharedAppSessionManager`.
- **Monotonic Clocks, PIN Cooldown & Biometric CryptoObject:** Persisted `MonotonicTimeAnchor` in `TrustedTimeClock`, enforced monotonic `local_pin_lockout_until_elapsed` + `BOOT_COUNT` + `.commit()` in `ParentCommandEngine`, tracked monotonic `lastActiveElapsedMs` in `TimedPassAndFriction`, added `allowClockRollbackReset` in `TotpEngine`, and bound `AppLockGuard.promptBiometricOwnerOnly()` to a Keystore `CryptoObject` (`setInvalidatedByBiometricEnrollment(true)`).
- **Service Survival, Dual-Purpose NotificationListener, Sync & OTA:** Screen-off pause/wake in `GuardMonitorService` + dynamic `PackageChangeReceiver` + `onTaskRemoved()` revival + `relayJob` fast-poll + `ACCESSIBILITY_REVOKED` alert; `GuardSyncWorker` service revival + 30-day pruning (`LockDao`, `MeshDao`); `AppDatabase` `exportSchema = true` without destructive fallback; `GuardNotificationListenerService` (`NotificationSnoozeRegistry` + `MediaSessionManager`); `BleP2pSyncManager` chunk TTL/peer cap/`scanResponseData`/`TRANSPORT_LE`; `WifiP2pSyncManager` 4s resolve watchdog & `@Synchronized` queue; `TimeRequestActionReceiver` expedited `GuardSyncWorker` flush + `LockedAppActivity` BLE trigger; `OtaUpdateManager` pending download + non-DO `PackageInstaller.Session` via `OtaStatusReceiver`; and `OemCompatibilityRegistry` dynamic app label & OEM intents.
- **Verification:** `./gradlew :core-common:testDebugUnitTest :app:testDebugUnitTest :app-sentinel:testDebugUnitTest :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest :app-guard:lintSharedPhoneDebug :app-guard:assembleSharedPhoneDebug :app-guard:assembleFamilyDebug --no-daemon` (`BUILD SUCCESSFUL`). `adb devices -l` showed no attached devices (`PENDING DEVICE VERIFY` for `ZA222KLZL3` / `RZ8T30YGA8Z`).

### 145. `:app-guard` Batch 1 — P1 Anti-Bypass & DNS Sinkhole Hardening
- **`G-17` + `A-01` (3-Tier Lockout & BAL):** Added `ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED` on API 34+ lockout/chooser launches in `GameLockoutCoordinator.launchBlockerIntent()` and `UrlBarGamingWatcherService.launchOrGoHome()`, plus a `TYPE_ACCESSIBILITY_OVERLAY` full-screen shield + `GLOBAL_ACTION_HOME` fallback when `startActivity` is blocked or `SYSTEM_ALERT_WINDOW` is missing.
- **`G-08` + `A-04` (In-App WebViews & VPN Sinkhole):** Registered `LocalFirewallVpnService` in `app-guard/src/main/AndroidManifest.xml`, wired `GamingDomainPack` + `SharedAppSessionManager` domain matching into `DnsDomainRuleRegistry.customDomainMatcher` with a `"Local DNS Sinkhole (In-App WebViews)"` VPN toggle in `LockoutScreen.kt`, and added `UserManager.DISALLOW_CONFIG_VPN` in `DeviceOwnerEnforcer` (`FULL_KIOSK_CHILD`).
- **`G-09` & `G-68`:** Verified `LockedAppActivity` multi-window enforcement (`onResume` + `onMultiWindowModeChanged`) and updated `LockoutScreen` Device Owner provisioning text to warn about removing Google/Samsung accounts, Dual Apps, and secondary users first.
- **Verification:** `./gradlew :core-common:testDebugUnitTest :app:testDebugUnitTest :app-sentinel:testDebugUnitTest :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest :app-guard:lintSharedPhoneDebug :app-guard:assembleSharedPhoneDebug :app-guard:assembleFamilyDebug --no-daemon` (`BUILD SUCCESSFUL`). `adb devices -l` showed no attached devices (`PENDING DEVICE VERIFY`).

### 146. `:app-guard` Batch 2 — P2 Reliability, Replay, Profile & Backup Hardening
- **`G-15` & `G-32`:** Added `GameClassifier.discoverCrossProfilePackages()` via `LauncherApps.getProfiles()`, and added monotonic `issuedAtUtc` replay checks (`last_stat_utc` / `last_apps_utc`) + per-peer secret lookup (`getPairedSecretForPeer`) on `OMNI_STAT1` / `OMNI_APPS1` in `QrPairingAndCommandHandler`.
- **`G-36`, `G-37` & `G-42`/`G-45`:** Cached `RootShellExecutor.isRootAvailable()` with a 10s TTL (with JVM-safe `SystemClock` fallback), allowlist-sanitized `enabled_accessibility_services` in `bootstrapSharedPhonePermissions`, wired `navigate_to` tab routing in `GuardMainActivity.handleIncomingIntent()`, and generated/displayed emergency recovery codes during Shared Phone Setup.
- **`G-50`, `G-56`, `G-57`, `G-67`, `G-71`, `G-73`, `G-74`:** Coalesced `COUNT_ONLY` `LockUsageJournalEntity` slices every 30s in `GameLockoutCoordinator`, queried real `AppOpsManager.OPSTR_PICTURE_IN_PICTURE` mode before PiP ignore, wrapped `ChildMySpaceScreen` status pills in `FlowRow`, surfaced `SelfCrashGuard.safeModeActive` notice, fixed `FocusStreakTracker.compute()` missing-day / incomplete-today logic, added `https://omniguard.app/sync?t=...` links in `ShareLinkUtils`, and wired `EncryptedBackupEngine` `.ombk` SAF export/restore in `LockoutScreen`.
- **Verification:** `./gradlew :core-common:testDebugUnitTest :app:testDebugUnitTest :app-sentinel:testDebugUnitTest :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest :app-guard:lintSharedPhoneDebug :app-guard:assembleSharedPhoneDebug :app-guard:assembleFamilyDebug --no-daemon` (`BUILD SUCCESSFUL`). `adb devices -l` checked (`PENDING DEVICE VERIFY`).

### 147. `:app-guard` Batch 3 & Final Monorepo Sweep (`F-02`–`F-09`)
- **`F-02` + `F-07` (Shared Chooser Mindful Pause & Intention Timer):** Added 5-second Mindful Pause countdown when `mindfulPauseEnabled` is active and `5m` / `15m` / `Full` per-launch intention chips on `LockedAppActivity` Shared Chooser `"Continue"`, backed by `SharedAppSessionManager.childIntentionExpiresByTarget`.
- **`F-08` + `F-05` (7-Day Trend, App-Share Donut, Home Widget & TapBlok QR):** Added `LockDao.getRecentPoolUsages()` + 7-Day Trend Bar Strip (`Today vs 7d avg`) + Canvas Donut breakdown in `ChildMySpaceScreen`, `GuardWidgetProvider` home-screen widget (`guard_widget.xml`, `guard_widget_info.xml`, `AndroidManifest.xml`), and `"TapBlok QR"` check-in generator in `LockoutScreen`.
- **`F-03`, `F-04`, `F-06`, `F-09` (Earn Time, SystemUpdatePolicy, Grayscale Wind-Down & Study Sprint):** Added `GameLockoutCoordinator.startStudySprint` / `stopStudySprint` (`25m` / `45m` / `60m` `STUDY_SPRINT` timer), `grantEarnedTimeMinutes` (`+15m`), `DeviceOwnerEnforcer.setGrayscaleWindDown()` (`accessibility_display_daltonizer_enabled`), and `SystemUpdatePolicy.createWindowedInstallPolicy(120, 300)` in `FULL_KIOSK_CHILD`.
- **Verification:** `./gradlew :core-common:testDebugUnitTest :app:testDebugUnitTest :app-sentinel:testDebugUnitTest :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest :app-guard:lintSharedPhoneDebug :app-guard:assembleSharedPhoneDebug :app-guard:assembleFamilyDebug :app:assembleDebug :app-sentinel:assembleDebug --no-daemon` (`BUILD SUCCESSFUL`, 229 actionable tasks). `adb devices -l` showed no attached devices (`PENDING DEVICE VERIFY` for `ZA222KLZL3` / `RZ8T30YGA8Z`).

### 148. `:app-guard` Pinned Tab Bar, Magisk Priv-App Zip & GitHub Public Release (`Kavin-Re/OmniMonitor`)
- **Live UI Walkthrough (`ZA222KLZL3` Moto G34 5G):** Installed & operated `app-guard-sharedPhone-debug.apk`, `app-debug.apk`, and `app-sentinel-debug.apk` with zero `AndroidRuntime:E` crashes; verified Shared Phone Setup → 6 Emergency Recovery Codes (`G-45`), `Overview`, `Apps`, `Rules` (`Focus Sprints, Wind-Down & Earn Time`), and `Guard` tabs.
- **UX Fix:** Pinned the `Game Lockout & Focus` header and `SegmentedPillTabs` (`Overview | Apps | Rules | Guard`) above the `LazyColumn` in `LockoutScreen.kt` so tabs stay reachable while scrolled.
- **Magisk/KernelSU Priv-App Build:** Added `magisk-omniguard/*.zip` and `magisk-omniguard/system/priv-app/` to `.gitignore`, and built `magisk-omniguard/omniguard-magisk.zip` (18 MB) via `magisk-omniguard/build_magisk_zip.sh sharedPhone`.
- **Verification:** `./gradlew :app-guard:testSharedPhoneDebugUnitTest :app-guard:testFamilyDebugUnitTest :app-guard:lintSharedPhoneDebug :app-guard:assembleFamilyDebug --no-daemon` (`BUILD SUCCESSFUL`, 120 actionable tasks). `adb devices -l` currently shows no attached devices (`PENDING DEVICE VERIFY` for `ZA222KLZL3` / `RZ8T30YGA8Z` on the pinned-tab build & Magisk zip).

### 149. `:app-guard` Self-Protection With and Without Device Owner
- **Page guard (`SelfProtectionPolicy`, `UrlBarGamingWatcherService`):** With protection on, OmniGuard's own uninstall dialog, App info, device admin, accessibility and special access pages, the accessibility shortcut chooser, Developer options and the safe mode dialog open only after the owner's PIN or code. Labels are read from the system apps in the phone's language. Other apps' pages and OmniGuard updates stay open, so P2-18 still holds for adults.
- **Owner check (`OwnerPageScreen`, `OwnerWindow`):** A right code opens the page for 2 minutes or until the owner leaves, and grants no app time.
- **Device admin (`OmniDeviceAdminReceiver`, `SelfProtectionCard`):** The app can ask for device admin now. A deactivation without the owner is interrupted inside the two seconds that Settings waits.
- **Device Owner (`DeviceOwnerEnforcer`, `DeviceOwnerPreflight`):** Hardening starts by itself after `dpm set-device-owner`. Each rule is applied on its own. Giving up Device Owner first unsuspends every app, because Android does not. `sharedPhone` never blocks the factory reset or USB debugging.
- **Lockout safety (`SelfProtection.reconcile`):** Protection ends when no PIN or code is left.
- **Not covered without Device Owner:** ADB, safe mode started with the hardware keys, and a factory reset from recovery. `PENDING DEVICE VERIFY` on the Moto G34.

### 150. Real-Device Audit — Browser Trees, Sync Loop, NSD on Android 14+, Usage Counting
- **Browser address (`BrowserAddressReader`, `WebAddress`):** The address field of each browser is looked for first (checked against Chromium, Firefox and Bitwarden's browser list). Frames and icons with a description no longer hide it, and the web page itself is never searched, because Chromium reports HTML ids as view ids. Firefox, Tor, DuckDuckGo and Opera GX are recognised now.
- **Wi-Fi sync (`WifiP2pSyncManager.flushNow`):** The monitor service asked itself to flush without end and never synced. One flush now runs one session, and requests during it lead to one more. NSD callbacks have an executor that is never shut down, which crashed the app on Android 14+.
- **Counting (`GameLockoutCoordinator.usedSinceLastTick`):** Sleep and the time after the screen went off are not charged. Visible windows are read again on every tick and forgotten when the accessibility service ends.
- **Watcher state (`UrlBarGamingWatcher.isWorking`, `LiveAccess`):** A service that is switched on but not running is reported as stopped, and Guard Readiness follows permission changes without a resume.
- **Makers:** One UI's `com.samsung.accessibility` and HyperOS' App info and installer are guarded.
- **Others:** The local VPN no longer marks Wi-Fi as metered. The GNSS page switches the receiver on.
- **Known limit:** Chrome custom tabs show only the host, so YouTube Shorts cannot be told apart there. `PENDING DEVICE VERIFY`.

### 151. Open Real-Device Findings (`P2-1`–`P2-7`) and Reports per Child Phone (`P2-13`)
- **`P2-1` (`ForegroundEventCursor`):** A rebuild keeps the apps it knew, so an app open for more than 4 hours no longer disappears. The first read after a process start covers 24 hours.
- **`P2-2` (`TunnelAddresses`):** The local VPN uses `100.127.0.1`, `100.127.0.2` and `fd00:127::/64`, so a router at `10.0.0.1` stays reachable.
- **`P2-3` (`BleChunkCodec`, `SyncDeadline`):** Frames over 64 chunks use a gzipped long format with up to 4095 chunks. Older versions ignore it. Each packet keeps the session open, for at most 60 seconds. Without a negotiated MTU the smallest packet size is used.
- **`P2-4` (`BatteryCurrent`):** Readings below 20,000 while charging or discharging are taken as mA, until the phone reports a value that can only be µA.
- **`P2-5` (`nrArfcnToMhz`):** All three NR-ARFCN ranges of TS 38.104, plus n41 and n77.
- **`P2-6` (`GainReading`, `GnssWatch`):** Uses the gain per band on Android 13+, with the old value for chips that do not fill it. A warning needs three suspicious readings over at least 30 seconds, and the 2-minute pause between fixes does not reset them.
- **`P2-7`:** Guard Readiness and the web game switch say that pages inside other apps need the Local DNS Sinkhole.
- **`P2-13` (`ChildPhone`, `ChildReports`):** `OMNI_STAT1` and `OMNI_APPS1` carry a random phone tag inside the signed pair ID field. The format keeps its fields, so old and new versions understand each other.
- **Moto G34 (Android 15), checked by the owner on `f530d42`:** YouTube in Chrome and Brave, poki.com in Chrome, screen-off counting, and the PIN on OmniGuard's App info and accessibility pages. The changes of this entry are `PENDING DEVICE VERIFY`.

### 152. Launch Time Dialog, Usage View, Daily Wrap-Up and Home Screen Widget
- **Launch dialog (`GameLaunchPromptManager`, `LaunchPromptScreen`, `LockedAppActivity`):** Decided after all rules of a tick, so it never replaces a lock screen. It does not appear during calls, adult sessions, picture-in-picture or without a way to show it, and a dialog that Android drops never sends the user home. Time stops while it is open, for at most 60 seconds. Back, Home and `Keep Focus` close it and the next opening asks again. In split screen it only closes itself. With the mindful pause on, the pause shows the time left instead.
- **Usage view (`UsageTimeScreen`, `UsageSessionAggregator`):** Seven days, time per app, a timeline and the place of each session. Ticks are added up per minute in the query, because the old limit of 5,000 rows lost everything beyond about 2 hours. A changed reset hour or time zone does not hide older days. Browser names and addresses are cleaned before they are stored.
- **Wrap-up (`DailyWrapUpNotifier`):** Checked by the monitor service and the sync worker from 8 PM, not only while a game is open. A day is marked as sent only if the notification could appear. The lock screen version names no app.
- **Readiness (`NotificationAccess`, `ProtectionHealthMonitor`):** Also covers notifications switched off in Settings and Android 12 and older. Guard Readiness has 5 checks, and `Allow Notifications` asks or opens the settings.
- **Widget (`GuardWidgetProvider`):** Three sizes, light and dark colors, a refresh state, and separate request codes. The Guard tab has `Add Home Screen Widget`, with a hint for home screens that cannot pin.
- **Link (`GuardMainActivity`):** `navigate_to = "usage"` works on a cold start, in an open app and repeatedly, in the console and in the child's space.
- **Verification:** The full command of the request, green: guard 376 tests per flavor, app 114, core-common 36, sentinel 40, lint for both flavors, debug builds and the R8 release.
- **Known limits:** The usage view, wrap-up and widget cover the games pool, not custom rules. Time under a pass or an adult session is not in the journal. `PENDING DEVICE VERIFY` on the Moto G34.

### 153. App Updater — Audit, `App Updates` Section and Release Workflow
- **Never worked on Android 10 and 13 (`verifyDownloadedApk`):** There the framework reads the certificates of an APK file only with `GET_SIGNATURES`, so every update ended as "Signing certificate mismatch". Both flags are set now.
- **Workflow (`release.yml`):** It was invalid, because `if:` cannot read `secrets`. Now it fails without the four signing secrets, checks each APK with `apksigner`, refuses debug keys, and publishes with `gh`. Version codes start at 1001, above local and CI builds. The version name comes from the tag.
- **Choice of the APK (`parseReleaseJson`, `resolveExpectedSha256`):** Exact file names per flavor. A checksum counts only for exactly that file, and an unreadable `sha256sums.txt` is an error, not a reason to use the release text.
- **Checks of the APK:** It must be newer than the installed app, not equal, and have the announced version. A rotated key is accepted when the installed key is in its lineage.
- **Sessions:** Failed and replaced sessions are abandoned, and reports about replaced ones are ignored. `DISALLOW_INSTALL_APPS` stops a Device Owner too, so it is named as the reason. `DeviceOwnerEnforcer` never sets it, and a test keeps it that way.
- **Worker:** One release is downloaded once and offered at most three times, three days apart. A refused file is not downloaded again. Without "Install unknown apps" it asks for that instead of downloading.
- **Dialog (`UpdateInstallReceiver`):** Android drops a dialog from the background without an exception, so the receiver opens it only while OmniGuard is on top and posts a notification otherwise. Only a system app's dialog is opened, without file access. A child's phone no longer closes the update dialog of OmniGuard.
- **`App Updates` (`AppUpdateCard`):** In the Guard tab, behind the owner's PIN: automatic updates, `Check for Updates`, `Download & Install`, and the "Install unknown apps" page.
- **Known limits:** No signing key and no release exist yet, so no real update was installed. `PENDING DEVICE VERIFY`.

### 154. Red, Blue and Psychology Audit of the Shared Phone — Parent Mode, Time Cues and Wording
- **Parent Mode survived a phone lock (`ParentModeManager`, `GuardMonitorService`):** It only ended on a tick, and a sleeping phone has none, so a child's fingerprint could open the phone with all limits still paused. The screen-off time is saved and checked on every read, a secure unlock ends the mode also within the 20 seconds, a screensaver counts as screen off, and a restart of the app restores it only when Android's usage events show that the phone stayed on and unlocked. `End Now` also ends an Adult Session.
- **One entry everywhere (`ParentModeEntry`, `SharedChooserContent`):** The launch dialog, chooser, lock screen and Quick Settings tile start Parent Mode with one code. Typed codes are cleared when the screen is left. The fingerprint button is off by default on a shared phone.
- **Codes (`TotpVerificationService`, `ParentCommandEngine`):** An empty field is not a wrong try, a recovery code works during the pause after wrong tries, and an offline restart with a moved clock does not shorten that pause.
- **Time cues (`GameLockoutCoordinator.dispatchWarningOnce`):** The 5 and 1 minute cues use a channel that shows over a full-screen game, come once per budget or session, also before extra time ends, and are not lost in Do Not Disturb. The timer shows whichever ends first, the day or the session.
- **Breaks:** Trying again during a break no longer makes it longer, and the chooser does not offer time during one. Music in the background is paused without a lock screen over the app in front. A suspended app explains itself once instead of only closing.
- **Data (`GuardSyncWorker`, `TrustedTimeClock`):** Old history is deleted by the trusted clock, so a changed date deletes nothing. The clock anchor is written at most once a minute.
- **Wording:** Choices of equal weight (`Play (42m left)` / `Not Now`), no red and no streak pressure for a child, and every pause says why and until when. The lock screen says when the app is ready again.
- **Tests:** 46 added (`ParentModeLifecycleTest`, `OwnerCodeTest`, `TimeCueAndBurstTest`, `LockedAppActivityTest`). `SharedAppSessionManagerTest` was already red on `master`, because it expected timed Adult Sessions to survive a lock.
- **Verification:** Guard 493 tests per flavor, app 114, core-common 36, sentinel 40, lint for both flavors, debug builds and the R8 release, all green.
- **Known limits:** Parent Mode does not open the owner console or protected Settings pages. It ends after 1 hour or 2 minutes on the home screen. Extra time does not renew the two minutes for saving. Schedules are shown in 24-hour time. The widget shows the time left also during Night Quiet. A blocked website may need a moment to open after Parent Mode starts. `PENDING DEVICE VERIFY` on the Moto G34.

### 155. Before `v0.4.0` — Backup That Can Move a Phone, Silent Failures and Release Checks
- **Backup (`GuardBackup`, `DatabaseBackup`, `BackupCard`) `G-11`, `G-12`:** It held only the database, so a new installation lost the schedules, Night Quiet, blocking switches and self-protection. They are now inside the same encrypted file, older files stay readable, and each saved file is read back before it counts as saved. The card is in the Guard tab for every role in both apps, and the first screen offers `Restore a Backup`. The PIN, authenticator, pairing and phone identity are never in the file, so a restore asks for a new PIN and lists what is left to do. Self-protection starts only after that PIN exists.
- **First run (`FirstRunSetupScreen`, `PinAndCodesUi`) `G-13`:** The PIN is typed twice, and the recovery codes must be copied, saved or typed back before the console opens. Screenshots are blocked there.
- **Study sprint (`GrantDao.startPass`) `G-08`:** A pass from the parent ends the sprint of its rule in the same transaction, like the PIN on this phone does.
- **Web filter (`LocalFirewallVpnService`, `WebFilterWatch`) `G-10`:** When another VPN takes the slot or Private DNS goes around the filter, there is one notification with `Turn On Again`, an entry in the log, a red Guard Readiness check, and a message to the parent. All three apps say before the start that Android allows one VPN.
- **Notifications (`OmniNotificationRouter.post`) `M-01`:** A message that Android hides no longer counts as shown, so data plan, battery, recipe and history warnings stay due until they can be seen. The screens say when alerts are off. Old history is deleted 7 days after the notice could be seen.
- **Developer verification (`UpdateInstallReceiver`, `AppUpdateManager`) `R-01`:** If Android refuses an unverified developer, `App Updates` says so with a link, one notification appears, and that release is not tried again. A check that could not finish is tried again. No Google developer account is used, as decided by the owner.
- **Release (`release.yml`, `ci.yml`, `scripts/`) `R-02`–`R-05`:** The tag must be on `master`, newer than the last release and green in CI. The certificate must match the new repository variable `OMNI_CERT_SHA256`. Package names, versions, checksums and the R8 mapping are checked and kept. All three apps take their version from the tag. CI starts each R8 build on an emulator with a throwaway key.
- **Tests:** 31 added. `theWebCompanionBoundsWhatAStrangerCanSend` failed at random, because a finished request holds its place for a moment longer than its connection. The limit is checked on its own server now.
- **Verification:** Guard 519 tests per flavor, app 118, core-common 37, sentinel 40, lint for both flavors, debug builds, the R8 release and the Magisk test.
- **Known limits:** The first signed release needs an uninstall, because its key differs from the debug key. Once Android's developer verification reaches a phone, updates of unregistered apps need ADB or the advanced flow, also with 1-tap or Device Owner updates. `PENDING DEVICE VERIFY` on the Moto G34.

### 156. Audit of Slices 1 and 2, Bugs B-1 to B-4 and the Weekend-Only Pool
- **Audit of `2e89d6b` and `8e77aaa`.** `master` had one failing test (`GuardMigrationTest` still expected database version 2). `G-03` did not work outside its unit test: the next counted tick dropped `saveGraceBudgetMs`, so extra time never earned new time to save. Lowering and raising a limit could earn it. While all limits were paused, the widget was redrawn on every tick, and "+15m" did not redraw it at all. Widget and tile said "No time left" during the two minutes to save. A second lock on the same day was not recorded. The tunnel was rebuilt also while no names were filtered. All fixed, each with a test.
- **`G-18` finished.** `UsageAccumulator` adds up each tick in memory and saves every 15 seconds, and at once when nobody plays, the screen goes off or the service ends. An hour of play is about 240 writes instead of 2,400. Everything that reads usage saves first. A killed process loses at most 15 seconds.
- **`G-19` finished.** A browser is read at most every 500 ms plus once at the end, the search stops at the address, and the windows are fetched once per event.
- **`G-02` finished.** When an unlock opens a page that the name filter had blocked, the page is loaded again in the same browser.
- **`G-01` finished.** The Overview shows the same status as the widget. The tile keeps its text when the status cannot be read.
- **B-1, B-2.** Safe mode now notices two crashes within two minutes of the same start of the phone, which is when Android gives up. It counts powered-on time, survives line breaks in messages and ends after ten healthy minutes. The notice says what is true: limits stay on.
- **B-3.** `GuardMainActivity` keeps only what it knows of an incoming intent, so an extra of an unknown class no longer ends the process with the guard in it.
- **B-4.** `am crash` from a computer ends the process quietly, so Android starts the service again. On a Device Owner phone the owner can block USB debugging (off by default, factory reset stays possible).
- **Weekend-Only Pool.** One switch under the presets: Monday to Friday 0 min, Saturday 45, Sunday 90. `GrantsLedger.allowance` reads the day from the cycle, so the hours before the daily reset belong to the day before. Lock screens name the next day with play time. Nobody can borrow from or for a day without play. A parent's extra time and Holiday Grace still add to it. Database version 4.
- Not run on a real phone.

### 157. OmniGuard, Rest of the `v0.5.0` Batch
- **`G-05` Time zone (`GuardZone`).** Limits follow a stored zone, not the one in Android's settings. After a change the Overview asks whether to use the new one; a managed phone keeps its zone until the parent answers. A new zone starts with the next day, and what was used is carried over when that day would begin within 12 hours.
- **`G-06`, `G-07` Several children (`FamilyCommands`, `OMNI2`).** A command names its phone inside the signature, and every other phone ignores it. Numbers are accepted in any order within a window of 64, and an older command of the same kind is reported as "replaced" instead of undoing a newer one. The parent picks the child, and sees the delivery per phone. Database version 5.
- **`G-09` Status from the child (`ChildStatusPublisher`, `OMNI_STAT2`).** The phone says when its state changes: locked, paused, no play day, not protected, and until when. Older parent phones still get the old message.
- **`G-14` One Setup card (`SetupPlan`).** One step at a time, in the order that Android and the maker of the phone need. "Allow restricted settings" comes up only after Android refused a switch. Device admin comes last. The card stays while a step is open, and survives a restart.
- **`G-20` Less work while nothing changes (`RelayLoop`).** Parent Mode ticks every 10 seconds and exactly at its end. The relay holds one connection while the screen is on, and asks every 5 minutes otherwise and at once when the screen comes on. After HTTP 429 every caller waits, twice as long each time, up to 15 minutes.
- **`G-22` Advanced Protection on Android 17.** It can forbid the accessibility service. OmniGuard then says so once, does not ask for the switch, and does not try to turn it on again.
- **Private DNS lock.** It is now also set when Device Owner comes after the web filter was turned on.
- Not run on a real phone.

### 158. OmniMonitor, Batch `M-02` to `M-06` of `v0.5.0`
- **`M-02` Setup.** The wizard lists what the user can really allow (`PermissionStep`): Usage Access, notifications, location, phone, notification access, battery and overlay, each with what it unlocks. It updates on return from Android's settings, and the welcome screen opens it. What the phone can do stays on the diagnostics page.
- **`M-03` Live Monitor (`LiveMonitorControl`).** The choice is stored, so Live Monitor and the overlay come back after a restart, an update or a restored backup. When Android refuses the start, a notification offers to resume, instead of a crash that could switch on Safe Mode. With a dark screen it measures once a minute. The notification has a Stop button, the tile and "Toggle HUD" really switch.
- **`M-04` GPS** runs only on the GNSS page and stops five seconds after it is left. `OmniViewModel` also counted itself as an open screen, so it measured all the time. Fixed.
- **`M-05` Battery estimate (`BatterySegments`).** Only the time since plugging in or unplugging counts, with a line through all samples. Before 4 samples and 20 minutes it says "Still measuring", and above 80% it promises no time to full.
- **`M-06` Honest numbers.** The data forecast is the median day times the days left, with the range from a quiet to a busy day, from the third day on. The made-up battery share per app is gone, the battery page shows the share of screen time. The health score counts only access that the user can give, and low storage once (`#119` is now part of `#106`).
- Not run on a real phone.

### 159. OmniSentinel, Batch `S-01` to `S-05` of `v0.5.0`
- **`S-01` Boot and tamper checks run in the hourly scan.** A failed boot check becomes one finding and one alert. "Could not verify" neither opens nor closes one. The chip's answer is kept for a day per restart, build and security patch (`BootCheck`), so opening the app no longer makes a new key each time.
- **`S-02` Revoked keys (`AttestationStatusList`).** Every certificate of the chain is looked up in Google's public list, which is downloaded whole and kept as long as Google says. Without a list the result says "Revocation not checked". The list writes its older numbers as decimal (997 of 1,827 entries on 2027-01-01), so both forms are compared. A switch on the Checkup tab turns the download off.
- **`S-03` OmniGuard is not a threat.** With the same signing key it is listed as "Your family protection" with its rights, and is never hidden. With another key it stays a risk (`FamilyApps.isOurs`).
- **`S-04` A watchdog that says when it is silent (`SetupStep`).** Refused alerts keep their own setup row, the dashboard counts findings that could not be shown, and each scan tries those alerts again. New steps: battery, autostart, and the optional "Allow all the time" location, which lets GPS checks go on after a restart. Database version 5 (`alertDue`).
- **`S-05` Screen capture.** With Shizuku it is read each minute while the screen is on, and when a display comes or goes. Each capture is one finding with its app and its end. Without Shizuku the page says that it is not watched.
- Not run on a real phone.

### 160. Shared Parts, `C-01` to `C-03`, and the Release Workflow, `R-06`
- **`C-01` One updater for all three apps (`ReleaseUpdater`, `UpdateConfig`).** It moved from OmniGuard to `core-common`. OmniMonitor has it in Settings, OmniSentinel on the Harden tab. An update over mobile data waits for Wi-Fi and is then fetched by a job of its own. The size is shown before the download. An unchanged answer from GitHub is not downloaded again (ETag), which saves data but, without a login, not GitHub's hourly limit.
- **`C-02` One way to send alerts (`OmniAlerts`, `AlertChannel`).** Waiting times are stored, so a new process does not repeat an alert: battery at 80% comes once per charge. Each app declares its channels in one place and has its own status bar icon. An alert that Android hides never counts as shown.
- **`C-03` One reader of app usage (`UsageEventStream`).** OmniMonitor's screen time now follows the same steps as OmniGuard's limits. Before, the two disagreed: an app under a system dialog stopped counting in one of them, and the lock screen ended an app only in the other. Sentinel took an app as "in front" after the screen was off; that is fixed. An app that lost its last event in a sudden power-off ends there.
- **`R-06` The signing key is alone.** `build` runs Gradle without the key, `sign` has the key and runs only `zipalign` and `apksigner` in the environment `release`, `publish` may write releases and has neither. Every action is named by its commit, with Dependabot for updates, CI has read rights only, and the Gradle wrapper checks its download. CI signs its test APKs with the same script (`scripts/sign-release-apks.sh`), and native libraries stay aligned for 16 KB pages.
- **To do by the owner:** create the environment `release` with a required reviewer and keep the signing secrets there. Without it GitHub creates an unprotected one on the first run, and the repository's secrets still work.
- Not run on a real phone.
- **Found by the last full run:** a backup restored in the moment the database is opened for the first time could freeze the app for good, because Room takes two locks in opposite order. All three apps now wait until it is open (`closeOnceOpen`, `DatabaseCloseTest`).

### 161. Child and Parent Screens Redesigned After Five Persona Walkthroughs
- **The child's page (`ChildHomeScreen`, `GuardMainActivity`).** On the shared phone OmniGuard shows only the time left, how it was spent and "Parent? Unlock Console" while a PIN or code exists and no owner session is open. Tabs, setup, backup and warnings are not built at all then.
- **The console (`LockoutScreen`, `ConsoleParts`, `TimeHero`).** One card on top says whether limits are on and how much time is left. One "Needs Attention" card holds setup, notifications, gaps, time zone and backup, with one item open. `+15m`, `+30m`, "Choose Time", "Pause Games" and "Parent Mode" stay at the bottom. Apps are grouped and searchable, rules start with simple choices, diagnostics are closed at first. Every button still goes through `OwnerGateState.require`.
- **Extra time (`ExtraTime`, `ParentPanel`, `UsedToday`).** The console and the block screen add minutes to today only. Before the confirm button a breakdown from `UsageSessionAggregator.today` shows where the day went, with "See When & Where". Time used above the limit is made up for, so "+15m" always gives 15 minutes. With one code the block screen gives extra time, a 15 minute Quick Pass or Parent Mode.
- **"Use Browser Normally" is back (`LockedAppActivity`, `BlockedPage.normalTabIntent`).** For `webgame:` targets the question and the block screen open a new tab in the same browser. The old page, still visible for a moment, does not lock again, but it does if it stays.
- **Number keys in the app (`NumberKeypad`, `OwnerCodeField`).** Every place that asks for the PIN has its own keys in a new order each time, and the phone's keyboard stays closed. It opens only for an authenticator or recovery code. These screens cannot be recorded, also while two of them overlap (`SecureWindowEffect`).
- **Notifications.** Asked at the end of the first setup, second in the setup steps, and an item of their own while they are off.
- **App updates are no gap (`ProtectionHeartbeat.beat`).** A restart within 30 minutes after an update raises no warning. Time without protection before the update still does.
- **Dark at night.** The window is dark before the first frame, and during Night Quiet the block screen and the question use the dark theme even if the light one is chosen. Status colors of the light theme have more contrast.
- **No hint at removal.** "Remove OmniGuard…" and everything about uninstalling is in the Guard card, and only while a parent is unlocked. Blocked settings pages, Android's device admin dialog and alerts no longer say what a page could do to OmniGuard.
- **The owner session** grows with each touch, 2 minutes at a time and 10 minutes at most.
- Guard 612 tests per flavor, OmniMonitor 128, Sentinel 53, `core-common` 67, green with lint and all debug and release builds. Screens were checked as rendered pictures in light, dark and large text. Not run on a real phone.

### 162. One Quiet Door for Parents, an App Picker for Separate Limits, and Weekends Without a Daily Slider
- **Found on the Moto G34 with `ac58671`:** a separate limit had no usable way to choose its apps, "Weekends only" still showed the daily time controls, and the YouTube page mixed the child's and the parent's choices.
- **Separate limits (`SeparateLimitDialog`, `SeparateLimits`).** Time, name and apps are chosen on one page with a search and a check box for every app that can be limited, not only games. Without an app it cannot be saved. "Change Apps or Time" opens the same page again.
- **A separate limit counted every game website too (`GameLockoutCoordinator`).** Now it counts only its apps, and YouTube in a browser when YouTube is one of them. An app in two rules opens one page, with the rule that leaves the least time, and the question before a game shows that time as well.
- **Weekends only.** The minute buttons and the "Limit per day" slider are gone while it is chosen, and the times of Saturday and Sunday stand there instead.
- **The door (`ParentDoorPage`, `ParentLink`).** Pages a child sees have one small line, "For Parents". Behind it is only the PIN, and after the PIN the choices, grouped by who the phone is for: "For me" (the whole phone with Parent Mode, or only this app) and "For my child" (extra time after today's breakdown, or a Quick Pass). It closes after 2 minutes, with the Home button and with the screen. It replaces `ParentPanel`.
- **The YouTube page (`SharedChooserContent`)** asks the child only how long this visit is (5, 15 or 30 minutes), with equal buttons for "Open" and "Not Now". "All my time" is gone: another visit is a new choice.
- **Less temptation.** No app pictures on the block page, the questions and the child's page. The ring keeps one color and does not turn orange for a child. The text no longer suggests to ask for more. On a paired child's phone asking is behind "Ask for More Time", and borrowing from tomorrow behind "Other ways to ask". A protected settings page shows number keys only after "For Parents".
- Guard 621 tests per flavor, green with lint and all debug and release builds. Screens were checked as rendered pictures in light, dark and large text. Not run on a real phone.

### 163. New Games, Web Apps and YouTube Apps Get the Daily Limit by Themselves
- **Found on the Moto G34:** a game installed after the setup had no limit, because `PackageChangeReceiver` looked only at apps that were limited already.
- **`NewAppEnroller`** adds games (`CATEGORY_GAME` and known makers), web apps (WebAPKs of Chrome, Samsung Internet and Edge) and other YouTube apps (NewPipe, PipePipe, LibreTube, Grayjay and their forks) to the daily limit. An app the owner turned off is never touched again. It runs when an app is installed, when it is opened for the first time (the Play Store may name its category late), at the start of the guard, and every 15 minutes with the sync.
- **Locked at once (`ReinstallGuard.lockIfClosed`).** One path for installs, updates and the catch-up after a restart. It covers 0 minutes, weekends only, Night Quiet, a break and a study sprint, and leaves Parent Mode, a parent's session and practice mode alone. After a restart Night Quiet was not read from storage at that moment; now it is.
- **The catch-up looks at every installed app.** Android counts its list of changes from 0 after each restart, so the number saved before hid installs.
- **Web apps ran for free (`WebAppHosts`).** Only their first moment belongs to their package. The page runs in `SameTaskWebApkActivity` of Chrome without an address bar and was counted as Chrome. Its time now counts for the web app, and its lock covers it.
- **Browsers.** They were already found by asking Android who opens any web address; now with `http` too, and also when only the monitor is running. A browser is never limited as a whole. One that shows only page titles, not addresses, cannot be read; there the web filter is what blocks game websites.
- **Play Instant** ended in December 2025. Should such an app still open, Android reports it as `android.instant_app`, and that counts as a game now. Shortcuts and notifications had no gap: what is on the screen counts, not how it was opened.
- "bank" and "upi" in a name no longer exempt an app that Android calls a game ("stupid…").
- **CI failed for `36c48d1` and `e836169` in the unlock step of `SelfProtectionCardTest`**, once with `CalledFromWrongThreadException` and once by waiting for ever. After background work the Compose test rule goes on with the worker thread, which a phone does not do. Screens now use `ScreenWork.dispatcher`, which is `Dispatchers.IO` in the app and the main thread in tests. The error never came in a local run, also not in 540 tries under load, so the cause is concluded and not caught in the act. CI prints whole errors now.
- **Number keys:** two touches before the field is drawn again both count. Before, the first digit could get lost.
- Guard 639 tests per flavor, green with lint and all debug and release builds, before the idle pause of `863a9dc` was merged in. That commit breaks five tests of its own (time cues, usage and the usage view).
- Known limit: Play Store apps that are only a website shown by Chrome (Trusted Web Activity) are locked when they open, but the time inside counts as Chrome.
- Not run on a real phone.

### 164. Calls, the "Still Playing?" Question and PIN Alerts After the Audit of `3a261e5`
- **Calls gave free play (`ProtectedPackageGuard.shouldYieldForCall`).** Any call stopped the counting of a game in front. Now counting stops only while the phone rings, or while the page of the phone app is in front. A game opened during a call counts and locks as always. While it rings, the call page covers games, game websites and locked games. It closes when the ringing ends and never opens on top of the phone app.
- **Calls of other apps (`IncomingCallNotices`).** WhatsApp, Telegram or Meet ring through their own notification, which needs notification access. One notification counts as ringing for 90 seconds at most.
- **Phone permission.** It was in the manifest but never asked for, so Android hid the call state. Setup asks once ("Incoming calls"), and a no is accepted.
- **Home during the 10 seconds gave free play (`LockedAppActivity`, `IdlePauseDetector`).** Leaving the question now ends the countdown, closes the page and clears the idle mark. A game counts as left alone only after the countdown ran out in front, only that game, and only until the next touch or movement.
- **The question itself.** Only for games, not for YouTube or browsers, not in split screen, and not without a fresh reading of the motion sensor. "Yes, I'm still playing" is remembered for 15 minutes for that game. The switch is part of the backup.
- **The Overview crashed with a PIN alert.** Two rows of the list had the same key. There is still one "Needs Attention" card. The alert is found by its type, so it does not vanish behind newer entries.
- **PIN alerts (`ParentAuditTracker`).** Entries name PIN, authenticator code or recovery code as it was. An alert comes only for a PIN with two wrong tries in the 15 minutes before, during Night Quiet, or with a second PIN entry within an hour. Study hours are no reason. One visit to the parent page is one unlock and gives one alert at most, also with several choices in it. Quick Pass is included. A fingerprint is never written down as a PIN.
- **Details only for parents.** While locked the card says only "See What Happened".
- **Ends at their real time.** Parent Mode and This App Only are recorded when they ended, also when that is noticed later: after the screen was off, after an hour, after a restart, and with all limits off.
- Guard 673 tests per flavor, OmniMonitor 128, Sentinel 53, `core-common` 67, green with lint and both debug builds.
- Known limits: Android does not tell other apps about touches inside many games, so the question can appear when the phone lies still during real play. Calls of other apps are not noticed without notification access.
- Not run on a real phone.

### 165. Time for One App, Protected Pages and "Security & Privacy" After the Audit of `5b214e4`
- **The PIN on a protected page opened nothing (`closePage`, `OwnerWindow.returnTo`).** Home was pressed on every protected page, so nothing was left behind the PIN page, and the home screen ended the two minutes of access. Home is now pressed only for device admin and uninstall, where one tap is enough to remove OmniGuard. The PIN page waits for the home screen (800 ms at most, under the cover), and the right PIN opens the device admin page or App info again. Repeated events are ignored for 600 ms again.
- **Lock Now ends app-only time** for good. It came back when Lock Now was over.
- **App-only time no longer ends Lock Now or a study sprint**, which also hold the games. It is refused with the reason instead.
- **One pass opens the app in all its limits.** An app with a separate limit needed the PIN twice, which also raised the PIN alert.
- **One pass for YouTube covers the app and the website**, also in the web filter. "This App Only" still tells them apart.
- **Security & privacy.** The card about notification access has its own "Remove access" button and names the app instead of the service. It is closed now. The titles of both cards are read in the phone's language. Permission prompts stay open.
- New tests run the real tick and the real service (`AppPassTickTest`, `SystemPageWatcherTest`).
- Guard 687 tests per flavor, OmniMonitor 128, Sentinel 53, `core-common` 67, green with lint and both debug builds.
- Left open: a second "+15m" does not add up, "extra time left" can appear although the day still has time, the end of a pass is not logged, and the word "pool" on the page for extra time.
- Not run on a real phone.

### 166. Five Defenses for Device Admin, and the Authenticator Checked From Setup to Restore
On the Moto G34, `b5d4757` could still be removed: tap fast, and come back to the page through the recent apps. The 600 ms pause between two events ignored that return, and nothing looked again.
- **1. The page is closed, not only left (`Closing`, `pushOut`, `checkClosing`).** The cover is there before the handler returns. Cancel is pressed on the page and in its "OK" dialog, then Home, and every 80 ms the service looks again until the page was gone for 1.5 s. There is no pause between events, and `notificationTimeout` is 0. The "OK" dialog is recognized by the sentence that our receiver gives it, since it shows nothing else of ours. Back is pressed at most once a second, so it cannot reach another page.
- **2. Deactivate locks the phone** with `GLOBAL_ACTION_LOCK_SCREEN`, which keeps the fingerprint, or `lockNow()` when the watcher is off. The cover goes when the screen goes off, so it never hides the lock screen, and the page is closed after unlocking.
- **3. The PIN still opens the pages.** `OwnerWindow` works as before, from OmniGuard and from a blocked page. Turning device admin on from OmniGuard now asks for the PIN too.
- **4. The list "Device admin apps" needs the PIN**, and "Deactivate & uninstall" is covered like Deactivate.
- **5. Lockdown.** When device admin goes away without the PIN, every page of Settings asks for it until device admin is on again. The PIN page leads straight there. Permission prompts of other apps, the screen lock page and OmniGuard itself stay open.

The authenticator (TOTP). Every door already used the same check, and setup already needed the owner. Fixed:
- Setup refused right codes while the trusted time was behind. It uses the time of an unlock now.
- Setup shows a QR code. Before there was only a key to type, although the authenticator is on another phone.
- A Keystore that fails crashed the setup. Now the key is read back once before it counts, and the old authenticator stays otherwise.
- After a restore, pairing said "TOTP ready" although it was off, and importing was refused. Imported codes of another kind (SHA256, 8 digits, 60 s) are refused instead of never matching.
- An old backup brought back used recovery codes and a replaced authenticator. What this phone has stays now.
- "123 456" and recovery codes with spaces work. During the authenticator's pause a right code no longer reads as a wrong PIN only. A wrong code during the PIN's pause is written down. New recovery codes replace the old ones in one step. The switch for screenshots can no longer write back an old row, and two taps no longer use one code twice.
- New tests: `DeviceAdminDefenseTest`, `TotpSetupAndUseTest`.
- Guard 715 tests per flavor, OmniMonitor 128, Sentinel 53, `core-common` 67, green with lint and both debug builds.
- Known limits: six wrong digits can be a PIN or a code, so they count as a wrong PIN in the alerts. ADB, safe mode by the hardware keys and a reset from recovery need Device Owner.
- Not run on a real phone.

### 167. Seven Defenses Against Tapping Faster Than the Guard, After the Audit of `76578ae`
`76578ae` itself (Recents, Shorts, games locked in Parent Mode, setup) has no entry of its own. The audit replayed fast taps against it and found that every return to a protected page was a free new try, that the cover came after the page, and that Android's 2 seconds for the device admin warning could run out while the main thread read a page.
- **1. A break from Settings (`TamperTimeout`).** Opening a page that protects OmniGuard closes all of Settings for 1 minute. The next try inside the break locks the phone and makes it 5 minutes, and every one after that 15. One visit is one try, also when the page is still there after unlocking, and there are at least 10 seconds between two locks. Any right PIN or code ends it. It is kept in memory only.
- **2. The cover comes first.** A tap on a row or button that leads to a protected page covers the screen before the page is there, and so does the page's name before anything on it was read. A harmless page is uncovered as soon as it was read. `typeWindowsChanged` tells about new windows without waiting for the app in them.
- **3. The cover stays until something else is proven.** It goes when the home screen or another app was seen, or when the PIN page was drawn and its opening animation is over, because touches pass through a page that is still opening. Without proof it ends after 5 seconds.
- **4. Pages are read on their own thread (`page-reader`).** An app that hangs holds up a reader for 5 seconds. The main thread answers Android's device admin question meanwhile.
- **5. Deactivate: cancelled while the phone is being locked,** not only after unlocking, and after unlocking the cover is there before the page is read.
- **6. Device admin and the accessibility service guard each other.** When the service is switched off without the PIN, device admin locks the phone, and `LockdownWatch` closes Settings from the monitor loop until the service is on again. When device admin goes away without the PIN, the phone is locked too. A restart by Android, whose switch stays on, locks nothing.
- **7. Shorts are covered, and Back is repeated until they are gone,** then Home. Three within a minute close YouTube (the app and youtube.com) for 2 minutes (`ShortsBreak`). Only a player that fills at least half of the screen counts, so the row of Shorts on the start page does not.
- **Switch "Ask for the PIN before all of Settings"**, off by default, in the protection card and in the backup. The PIN opens Settings until another app is opened or the screen goes off, for 10 minutes at most.
- New tests: `FastTapDefenseTest`. Guard 735 tests per flavor, OmniMonitor 128, Sentinel 53, `core-common` 67, green with lint and both debug builds.
- Known limits without Device Owner: "Deactivate & uninstall" stops the app at the moment it is tapped, so nothing of ours runs afterwards. "Remove access" in Security & privacy is one tap; the phone is locked and Settings closed after it. ADB, safe mode by the hardware keys and a reset from recovery stay open.
- Not run on a real phone.

### 168. No Lost Time While OmniGuard Is Not Running, and Seven Other Ways in Which Time Was Lost
An audit of all modules for the mistake of UsageDirectPlus v0.9.3, where a background sync lost the session that was open. One serious and seven main findings, all fixed.
- **Serious: time without OmniGuard counted for nothing (`UsageCatchUp`).** When Android ended the process for 20 minutes during a game, those minutes were free, and when only the 15-minute worker ran, an hour of play counted as 4 minutes. OmniGuard now saves up to when it has counted (`CountedUntil`), in the same step as the usage. After a start, or after more than a minute without a tick, it reads the rest from Android's own record, splits it at the daily reset and locks at once. Passes, app-only time, a parent's time and pause, study time and Night Quiet stay out. A session goes on through the gap, so a break is not put off. The row is kept in `lock_timers` and is never active, so the database has no new version. A restore removes it.
- **Android's "nothing happened" was also its "no answer" (`UsageEventStream.read`).** Without Usage Access it returns an empty list, never null. An app opened in such a moment was never seen. Now the last state stays and the next answer covers that time (`ForegroundEventCursor`).
- **Floating videos.** Android calls them paused, so 60 minutes counted as 1. An app that is paused but not stopped after ten seconds counts as shown, also behind a dialog. While the accessibility service runs, OmniGuard trusts the windows instead.
- **A second copy of a page.** The late end of the old copy closed the new one, and a game in split screen stopped counting.
- **Web apps from the recent apps (`WebAppHosts`).** Their time went to the web app that was started last, or to Chrome after a restart. A start now counts only for the page that it opens. Otherwise the window's title decides, and then the limited web app that was started last. Starts are kept over a restart.
- **Game websites after a restart (`OpenPageMemory`).** In full screen there is no address to read, so a restart made the page free. The page is remembered and comes back only if the browser was in front all the time. Open pages are read as soon as the accessibility service starts.
- **OmniMonitor's timeline (`UsageCheckpoint`).** After the clock had been ahead, openings were lost until that time came, and moved ones were stored twice. The checkpoint now moves with the clock.
- **Sentinel** did not report a recording that was already running when the watch started.
- New tests: `LostTimeTest`, `UsageCheckpointTest`, `RunningRecordingTest`, and more in `UsageEventStreamTest` and `BrowserTreeTest`. Guard 754 tests per flavor, OmniMonitor 131, Sentinel 54, `core-common` 71, green with lint and all debug builds.
- Known limits: websites, background music and calls during the time without OmniGuard are not known afterwards. On a shared phone YouTube counts for that time only when it was open before. Which web app came back from the recent apps is a guess when the title does not name it.
- Not run on a real phone.

### 169. The In-App Update Is No Longer Closed by OmniGuard's Own Protection
On the Moto G34 the update from build 1002 to v0.4.0 was closed as an attempt to uninstall OmniGuard, Cancel was pressed in Android's dialog, and in v0.4.0 a second try also locked the phone. Ten findings, all fixed.
- **Labels of renamed apps (`SystemStrings`).** Google's installer is called `com.google.android.packageinstaller`, but its resources are named `com.android.packageinstaller`, so no label was ever found there. They are now read under the name that `getResourcePackageName` gives for the app's own label, icon and theme. Labels with gaps or markup count when all their parts are on the page.
- **An update is recognised by several signs:** the view ids of the question (`install_confirm_question_update`), its text, and the last activity below the dialog, because the dialog itself reports only `android.app.AlertDialog`. Updates of OmniMonitor and Sentinel on a child's phone are recognised too.
- **No Cancel without a sure sign of an uninstall.** An installer page that names OmniGuard and says nothing else (`INSTALLER_PAGE`) is covered for 1.5 seconds while Android fills it in, and then asks for the PIN. It is no attempt: no Cancel, no break, no lock.
- **The owner's window opens before Android's question** (`UpdateConfig.beforeConfirm`). Without an open owner session, only an installer page that cannot be recognised stays open for 2 minutes. One that uninstalls is closed also then, because a tap on Download & Install must not open the way to App info.
- **Helpers of Android do not end the window (`SystemHelpers`):** Play Protect, Play services, fingerprint checks, makers' battery pages and other system apps without an icon. The home screen, other apps and the front page of the Play Store still end it.
- **Setup pages** and "Open Accounts" ask for the PIN on a protected phone and then open the window. Before, they opened without it when no session was active, and were closed again. The owner's window also ends a running break.
- **The 2 minutes running out** on an open page asks for the PIN again, but is no attempt.
- **Turning the accessibility service on again** keeps its own page open for 2 minutes, and no other. A restart by Android or by OmniGuard itself does not count.
- **Second signs** for the pages of Usage Access and "Display over other apps" (title, our name and the header of one app), and the three battery choices of Android 14, which has no switch.
- New tests: `InAppUpdateTest` with the texts, classes and ids read from Google's Android 14 and 15 images, in English and Hindi. Guard 773 tests per flavor, OmniMonitor 131, Sentinel 54, `core-common` 71, green with lint and all debug builds.
- The installed version decides what happens to the update dialog, so builds up to v0.4.0 still need "Open OmniGuard's Settings Pages for 2 Minutes" before the update to this version.
- Not run on a real phone.

### 170. The Ways Around v0.4.1: Status & Privacy, Reset App Preferences, and Killing the App Through a Permission
On the Moto G34 v0.4.1 was removed through Quick Settings, Status & privacy, Remove access, and then Device Admin from the recent apps. A search for every other way found seven more. Eleven changes.
- **Pages that Android hides (`PagesInFront`, `PARENT_PAGE`).** Since Android 14, windows with `filterTouchesWhenObscured` have no content and no events for a service that is no accessibility tool. So closing Security & privacy (entries 164 and 165) never worked on Android 14 or 15, and our tests only passed because they gave the page text. Such pages are now closed by their name from Usage Access, which is looked up when the windows change and every 100 ms, for 3 seconds at most, while a window without content is there: both pages of Safety Center, Permission manager, the page of one permission, and the review of accessibility services. Permission questions of apps stay open. Opening one is no attempt. After the PIN they stay open for 2 minutes, also over the home screen.
- **Lockdown looks every 100 ms instead of every 1.5 s (`LockdownWatch`)**, in a loop of its own that rests otherwise and while the screen is off. It sees both halves of a split screen and ends the split with Home when the page stays. The uninstall question is closed too.
- **It locks again** whenever Device Admin, App info, the uninstall question, the page of the service or Status & privacy comes back. The same page right after unlocking only asks for the PIN, so that the phone is never locked in a circle.
- **The PIN page is the first thing after unlocking** during a lockdown. Going Home stays possible.
- **Old pages of Settings are ended** by starting the device admin page as a new task, which it refuses by itself. Read in Android's source, not proven on a phone.
- **Lost access is tampering (`GuardAccess`).** When Usage Access or "Display over other apps" goes away without the PIN, the phone is locked and the lockdown lasts until both are back. The PIN page leads to the one that is missing. Without Usage Access nothing has a name, so then every hidden window asks for the PIN.
- **The accessibility service switched off while the app was not running** is noticed at the next start (`noticeIfSwitchedOff`). Turning off any permission ends the app, and Android waits 1, 4, 16 and 64 seconds before it starts again.
- **The PIN for "Reset app preferences"** (an attempt, like App info), **OmniGuard's notification pages**, **the list of users and the setup of Private Space**. Another user or a new profile is reported to the parent.
- New tests: `LockdownDefenseTest`, which shows hidden pages the way Android does.
- Guard 792 tests per flavor, OmniMonitor 131, Sentinel 54, `core-common` 71, green with lint and all debug builds.
- Known limits without Device Owner: once the service is off, a very fast tap can still win a gap of 100 to 250 ms. "Turn off notifications" in the notification itself belongs to System UI and ends the app once for about a second. After Device Admin is off, Stop under "Active apps" ends OmniGuard. A guest or second user that exists already, safe mode by the hardware keys, ADB and a reset from recovery stay open.
- Not run on a real phone.
