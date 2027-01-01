# OmniMonitor — Final Vetted Architecture & Roadmap

> **License:** `GPL-3.0-only` (audit every dependency for strict compatibility; Exodus tracker DB is `ODbL 1.0`).  
> **SDK Configuration:** `minSdk = 29` (Android 10) · `compileSdk = 36` · `targetSdk = 36` · `AppDatabase` `v4`  
> **Development Log:** See [DEVLOG.md](file:///home/kavin/Github_projects/Personal%20Projects/App%20usage%20and%20data%20combined/DEVLOG.md)

---

## 1. Pre-Development Gate: 10-Point Capability Probe
Before building the full v1.0 Room/UI layers, validate actual OEM behavior on target hardware (primary device + Pixel + Samsung + another Android version):

1. **Usage Access:** Retrieve foreground `UsageEvents` & screen transitions.
2. **`UID_TETHERING`:** Verify whether `NetworkStatsManager` returns tethering traffic for an ordinary app.
3. **Hotspot State:** Detect hotspot activation/deactivation reliably across OEMs.
4. **`NetworkStatsManager`:** Verify which device-wide and per-UID stats are accessible.
5. **CPU Statistics:** Verify which CPU metrics (`Process.getElapsedCpuTime()`, frequencies, `/proc/stat`) work without root.
6. **Battery Current:** Verify `BATTERY_PROPERTY_CURRENT_NOW` (µA) and voltage (mV) sign conventions and reliability.
7. **Notification Listener:** Verify accessible `StatusBarNotification` metadata.
8. **Background Execution:** Verify foreground-service survival across screen-off and process recreation.
9. **Shizuku:** Verify which extended diagnostics (`READ_LOGS`, `BATTERY_STATS`, `AppOps`) work when authorized.
10. **Reboot Recovery:** Verify `bootId` + `elapsedRealtimeMs` + `timestampUtc` reconstruction across reboots.

---

## 2. Core Architecture (CQRS + Capability Manager)

### 2.1 Source of Truth & Unified Timeline
- **Specialized Tables = Source of Truth:** `battery_samples`, `network_samples`, `usage_events`, `notification_events`, `hotspot_sessions`, `screen_events`, `network_switch_events`.
- **`device_events` = Normalized Timeline Index:** Updated in the **same Room transaction** as the specialized record.
  ```kotlin
  @Entity(
      tableName = "device_events",
      indices = [
          Index(value = ["source", "sourceEventKey"], unique = true),
          Index(value = ["timestampUtc"])
      ]
  )
  data class DeviceEvent(
      @PrimaryKey(autoGenerate = true) val id: Long = 0,
      val timestampUtc: Long,
      val elapsedRealtimeMs: Long,
      val bootId: String,
      val endTimestampUtc: Long?,
      val durationMs: Long?,
      val eventType: String,
      val source: String,
      val sourceEventKey: String?,
      val confidence: Float?,
      val summary: String,
      val metadataJson: String?
  )
  ```
- **Usage Ingestion Pipeline:** Periodically query `UsageEvents` from the last saved checkpoint, deduplicate via `(source, sourceEventKey)`, commit to Room, and update the checkpoint (since Android retains raw `UsageEvents` only for a few days).

### 2.2 Platform & Privacy Rules
- **Battery Wattage:** $P(W) = \frac{V(mV) \times I(\mu A)}{10^9}$ (sign-aware for charge vs. discharge; rolling-rate ETA).
- **Notification Privacy Tiers:** Store `packageName`, `timestamp`, `category` by default; `title` opt-in; `body` disabled by default; enforce retention & backup exclusion.
- **CPU Capability Tiers:** Standard (`Process.getElapsedCpuTime()` + public metrics) vs. Extended (authorized Shizuku/ADB). Do not depend on `/proc/stat`.
- **Foreground Services & Permissions:** Select FGS type per operation (avoid abusing `specialUse` or `dataSync` 6h limits on Android 15+); scope Android 17 `ACCESS_LOCAL_NETWORK` to LAN/router/local-firewall operations.
- **Release Readiness:** Permanent `applicationId`, backed-up signing key, Google developer verification (2026–2027 rollout) & F-Droid reproducible build compatibility.

---

## 3. Release Slicing

### Version 1.0 — Device Intelligence (MVP)
- **Capability Manager:** Central access/availability screen (Standard / Special / Extended).
- **Battery Intelligence:** Drain, charging, temperature, wattage, rolling-rate ETA, history.
- **Usage Intelligence:** App usage, screen events, unlocks, pickups (with Room ingestion pipeline).
- **Between X and Y:** Unified historical timeline (`DeviceEvent` + specialized tables).
- **Network Essentials:** Live interface throughput, connectivity transitions, historical data usage & quota alerts.

### Version 1.1+ — Expanded Suite
- **v1.1:** Hotspot/tethering analytics & Notification interruption correlation.
- **v1.2:** Storage treemap (`StorageStatsManager` + `MediaStore` + SAF) & CPU/RAM monitoring.
- **v1.3:** Sensors (`getSensorList()`, Compass, Level, Lux, CSV) & Shizuku extended diagnostics (`READ_LOGS`, `BATTERY_STATS`).
- **v2.0 (Separate Milestone):** Local VPN Firewall (TUN IPv4/IPv6 forwarding, DNS filtering, per-app rules, opt-in `.pcap` export).
- **Release Engineering:** Glance widgets, `GPL-3.0-only` + `ODbL 1.0` compliance, F-Droid `fastlane/` metadata, signed release APK.

---

## 4. Independent Audit Blueprint & Fix-First + Sprint 0
- **SDK Policy:** `minSdk = 29` · `compileSdk = 36` · `targetSdk = 36`, with `dependenciesInfo { includeInApk = false; includeInBundle = false }` for F-Droid reproducible-build compliance.
- **Security & Correctness (Fix-First):**
  - Neutralize CSV formula injection (`=`, `+`, `-`, `@`, `\t`, `\r`) in `TelemetryExporter`.
  - Do not establish a dummy VPN tunnel in `LocalFirewallVpnService` when `blockedPackages` is empty.
  - Export Room v1 schema (`room.schemaLocation` + `exportSchema = true`), verify against live `omnimonitor.db`, enable `WRITE_AHEAD_LOGGING`, and add `MIGRATION_1_2` (`coverage_ledger`, `boot_sessions`, `capability_snapshots`, `monitoring_sessions`) + `MigrationIntegrityTest`.
- **Unified Blueprint (124+ Telemetry Categories & Observability):**
  - **Coverage Ledger (`coverage_ledger`):** Tracks which collectors ran, succeeded, or were skipped/restricted in each window so gaps are never mistaken for zero activity.
  - **Privileged-Access Watch (`capability_snapshots` + `CapabilityManager`):** Tracks capability transitions across Standard, Special Access, Shizuku (`IBinder.DeathRecipient`), and ADB modes.
  - **9 Failure Detectors (`MonitorRuntime`):** Detects FGS start restrictions (`ForegroundServiceStartNotAllowedException`), Shizuku binder death, Usage Access revocation, Notification Listener unbind, VPN revocation, `NetworkStatsManager` restriction, `READ_LOGS` restriction, DB/migration errors, and low-memory/storage pressure.
  - **Incremental Package Inventory (`PackageInventoryRepository`):** Uses `PackageManager.getChangedPackages(sequenceNumber)` + `Settings.Global.BOOT_COUNT` to avoid redundant full 506-package scans.

---

## 5. Audited Sprints A, B & C Blueprint

### 8 Android API Trap Fixes
1. **T0 vs. Shizuku Standby Buckets:** Standard mode reads app-own `UsageStatsManager.getAppStandbyBucket()`; device-wide buckets require Shizuku/ADB (`am get-standby-bucket`).
2. **Closed-DB Checkpoint Backup (API 29 SQLite 3.22):** Avoid `VACUUM INTO` (SQLite 3.27+); close/checkpoint WAL and copy `omnimonitor.db` safely.
3. **`PendingIntent` on `TileService` (API 34+):** Use `startActivityAndCollapse(PendingIntent)` on API 34+, falling back to `Intent` on older APIs.
4. **Visible-Overlay-First HUD Rule:** Only show 1 Hz floating HUD (`SYSTEM_ALERT_WINDOW`) when explicitly toggled and permission-granted; fall back cleanly to foreground notification.
5. **SAF for `.thumbnails`:** Use Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) for restricted `.thumbnails` / Android/media directories.
6. **Block-Only VPN Labeling:** Explicitly label `LocalFirewallVpnService` as a *Block-Only Local VPN* (routes only blocked UIDs; cannot coexist with another active VPN).
7. **IP-Only LAN Scan:** Probe local `/24` subnet via `InetAddress.isReachable` / TCP port probe + `NetworkInterface` rather than reading `/proc/net/arp` (blocked on Android 10+).
8. **PBKDF2 + AES-GCM Chunked Backup with `sqlite_master` Validation:** Encrypt DB/prefs backups with PBKDF2-HMAC-SHA256 + AES-256-GCM chunks and validate `sqlite_master` before restore.

### 11 New Additions
1. Data-plan burn-rate forecast (`daysRemaining`, projected end-of-cycle usage)
2. Storage-full forecast (GB/day growth trend & days to full)
3. Overnight sleep report (nighttime idle drain %, screen-off %/hr)
4. Unused apps detector (last used >30 days)
5. Notification noise ranking (notifications per hour / per app)
6. App lock / `FLAG_SECURE` privacy toggle
7. Collector health page (`collector_coverage` ledger & failure detectors)
8. Private DNS comparison (`DnsResolver` vs DoH/system DNS latency)
9. mDNS / Wake-on-LAN / Subnet CIDR calculator
10. TLS Certificate expiry watch (days remaining alert)
11. Redacted support bundle export (strips PII/titles/SSIDs/IPs)

### Sub-Sprints
- **A1:** `MIGRATION_3_4` (verified against `3.json`), `collector_coverage`, `charge_sessions`, `timeline_notes`, `signal_deadzones`, `sim_airplane_events`, Fg/Bg Data Split, Data-plan burn-rate forecast.
- **A2:** Unified App Dossier (`Flow<CapabilityResult>`), Per-App Drain Attribution, Media/Thumbnail Bloat & Storage-full Forecast, Standby/Wakeup Timeline & Unused Apps.
- **B1:** Byte-bounded `LruCache` App Icons + Adaptive/Monochrome layers, Scrubbable Charts & Tap-to-Zoom Treemap, Self-Crash Guard + Setup Wizard + Encrypted Chunked AEAD Backup/Restore + Redacted Support Bundle.
- **B2:** Quick Settings Tiles (`PendingIntent` API 34+), Rules Engine (hysteresis/cooldown/kill switch), Widgets, Compare Windows + Ask Your Timeline + Digest + Safe HTML/MD/CSV Reports + App Lock/`FLAG_SECURE`.
- **C1:** VPN `getConnectionOwnerUid` + 3s Wi-Fi-bound Check, Wi-Fi Channel Graph + IP-only LAN Scan + Ping-TTL Traceroute + RDAP/Whois + Wi-Fi QR + SSRF-safe HTTP Inspector + Private DNS comparison + mDNS/WOL/Subnet Calc + Cert expiry watch.
- **C2:** Named Device Snapshots & Diff, Split-aware APK Export + Protected-Package Shizuku Freeze/Restore + Privacy Hygiene Checklist.
- **C3:** Interactive Hardware Self-Test Suite, Floating 1Hz HUD, `strings.xml` i18n, TalkBack & Landscape polish.

---

## 6. Post-C3 Depth Passes (All 113+ Features — Reference-Tool Depth)

Once `A2 → B1 → B2 → C1 → C2 → C3` are verified on hardware, deepen every single module across 6 focused passes (each gated by golden-fixture unit tests, Moto G34 5G `adb` verification, and a `git commit`).

### Pass 1 — Data, Hotspot, Plans & Network Accounting (`#1–#3, #17, #29, #48, #54, #55, #72, #79, #85, #89–#91, #102, #106, #110`)
- **Accounting (`#1–#3`):** `NetworkStatsManager` per `(uid, state)` (`STATE_FOREGROUND` vs `STATE_DEFAULT`), assert `fg + bg ≈ total`, separate `UID_TETHERING` / removed / shared UIDs, rolling 1h/24h/7d averages + burn-rate confidence interval (`daysRemaining` min/median/max).
- **Hotspot (`#2`):** Decouple `isWifiApEnabled` state from `UID_TETHERING` coarse-bucket deltas; correlate each session with battery `%` drop and peak `°C`, labeling bucket lag.
- **DNS, TLS & Waterfalls (`#48, #89–#90`):** Bind probes to the target `Network`; measure `DNS → TCP → TLS → TTFB → Body`; `DnsResolver.rawQuery()` (`A/AAAA/MX/TXT/NS/CNAME/SOA`); strict TLS chain validation + SCT/SAN/ALPN inspection.
- **Wi-Fi, LAN & RF (`#17, #29, #54, #72, #79, #85, #91`):** `LinkProperties` + `NetworkInterface` MTU/flags; estimated Wi-Fi channel overlap with scan-age badge (4 scans/2 min limit); current-subnet-capped LAN scan (no fake MAC/vendor claims); queued `NsdManager` resolves; Wi-Fi 6/6E/7 & P2P/Aware/RTT flags; opt-in WOL & CIDR calc.
- **Cellular & 2G Anomaly (`#86, #110`):** `EARFCN`/`NR-ARFCN` → 3GPP band/MHz; `NR` registered/connected/`NSA` vs `SA`; `PCI/TAC/RSRP/RSRQ/SINR`; ~30s hysteresis dead-zone debounce ignoring airplane mode; label sustained 4G/5G→2G drops as *anomaly*, never *"IMSI catcher"*.
- **Sockets (`#55`):** 3-tier truth model — own sockets (`T0`), VPN flows via `getConnectionOwnerUid()` first-packet TTL cache (`T1`), Shizuku diagnostics (`T2`).

### Pass 2 — Usage, Notifications, Pickups & Between X–Y (`#4–#5, #8, #30, #41, #60, #92–#93, #108`)
- **Session Pairing (`#4`):** Incremental `ACTIVITY_RESUMED` / `ACTIVITY_PAUSED` pairing from checkpointed `UsageEvents` (missing pairs, crashes, 23h/25h DST days); separate `screen_events` and `unlock_events`.
- **Between X & Y Oscilloscope (`#5`):** Synchronized multi-track scrub across *Screen, Unlocks, Notifications, Battery W/°C, Net KB/s, Signal dBm, Hotspot, Notes*; CUSUM change-point detection; `X₁–Y₁ vs X₂–Y₂` normalized by *observed* time.
- **Notifications & Wake Coincidences (`#8, #60`):** Tiered privacy (metadata default, title opt-in, body never stored), Android 15+ redaction detection, hourly heatmap, burst/night noise ranking, `±3s` wake-coincidence windows (*never* claiming cause).
- **Sleep & Unplugged SOT (`#70, #92–#93`):** `elapsedRealtime()` vs `uptimeMillis()` Deep Sleep %, `BOOT_COUNT` reboot streaks, exact SOT/idle-drain since last unplug split at reboots/gaps.

### Pass 3 — Storage, Disk & Filesystem Forensics (`#6, #26, #37, #64, #66`)
- **Squarified Interactive Treemap (`#6, #26`):** Layout on `Dispatchers.Default`, merge sub-tap tiles into *"Other"*, cache per `(node, size)`, drill-down breadcrumbs, TalkBack list parity, `StorageManager.getStorageVolumes()`.
- **2-Stage Duplicate & Bloat Engine (`#6, #66`):** Size bucket → 64 KB head/tail hash → full SHA-256; `.thumbnails`/`.nomedia`/messenger bloat via SAF/all-files with *scanned vs. inaccessible* coverage; orphan detection protecting `Databases`/`Backups`.
- **Magic-Byte & Generation Deltas (`#64`):** Header vs. extension mismatch detection; `MediaStore` generation columns (API 30+) for *"modified in last 1h"*; equal-coverage daily growth deltas.
- **Storage I/O Benchmark (`#37`):** App-storage vs. SAF sequential + random-4K MB/s & `p50/p95/p99` latency, bounded and cancellable.

### Pass 4 — CPU, RAM, Battery & Thermal Physics (`#7, #28, #36, #50, #59, #67, #81, #94–#95, #101, #104, #111`)
- **Energy Integration & Sessions (`#7, #59, #111`):** Pure `plugged` reducer for `charge_sessions`; trapezoidal $P(t) = V(t) \cdot I(t)$ mWh integration over `elapsedRealtimeMs`; CC/CV taper/throttle/hold phase detection; matched `(levelBand, tempBand)` charger fingerprints; API 34+ `BATTERY_PROPERTY_CYCLE_COUNT`.
- **Drain Attribution (`#101`):** Standard weighted estimate (foreground time, screen, network) with **Unattributed %** and confidence grade (no fake mAh/app); Shizuku `dumpsys batterystats --checkin` (never `--reset`).
- **CPU, Memory & Exits (`#28, #36, #50, #81, #94–#95`):** `Process.getElapsedCpuTime()`, `Debug.MemoryInfo` (PSS/native/graphics/swap), `ComponentCallbacks2` trim history, `ApplicationExitInfo` (`CRASH`, `ANR`, `LMK`, API 37 `MemoryLimiter`), `getThermalHeadroom()` (handle `NaN`, slow poll) + `dT/dt` forecast, `Os.sysconf(_SC_PAGESIZE)`, `T2` `/proc`/dexopt/DropBox.
- **Bounded Thermal Stress (`#67`):** Controlled multi-core load charting throughput vs. `thermalStatus` with automatic thermal/battery abort.

### Pass 5 — App Forensics, Privacy, Security & OS Integrity (`#9, #15–#16, #22–#24, #27, #33–#35, #43–#47, #51, #56–#58, #63, #69, #77–#78, #84, #87–#88, #103, #105, #109, #112`)
- **Isolated Binary Inspector (`#22, #35, #51, #56, #109`):** `isolatedProcess` streaming ZIP/APK/ELF/DEX parser counting *actual inflated bytes* (ZIP-bomb guard): `PT_LOAD` 16 KB alignment (`Long` bounds), base+split `.so` framework signatures (`Flutter`, `RN`, `Unity`, `Cronet`), DEX string table (flag `http://` as *possible*, not confirmed cleartext), v1–v4 signing schemes (`"not verifiable"` without `.idsig`).
- **Attack-Surface Graph (`#23, #33, #43–#46, #88`):** Exported `A/S/R/P`, permission strength, `grantUriPermissions`, manifest `BOOT_COMPLETED` receivers, `sharedUserId`, `allowBackup`/extraction rules, `RoleManager`, `DomainVerificationManager` AppLinks/URI collisions.
- **Privileged-Surface & Update Diff Watch (`#16, #27, #34, #63, #78, #105, #112`):** Accessibility, Device Admins, Notification Listeners, Active VPNs, IMEs, Autofill, user `AndroidCAStore` certs; `app_inventory_snapshots` permission/component creep diffs (*"before first snapshot unknown"*).
- **OS Integrity & Activity (`#47, #57–#58, #69, #77, #84`):** `MATCH_APEX` versions/paths, hardware `KeyGenParameterSpec` Key Attestation (`RootOfTrust`), `getprop`/`SELinux`, shared libs, debugging posture; Camera/Mic `AvailabilityCallback`/`AudioRecordingCallback` labeled *"in use"*.

### Pass 6 — Hardware, Media, Sensors, GNSS & Active Tools (`#14, #18–#21, #25, #32, #38–#39, #42, #53, #61, #65, #68, #71, #74–#76, #80, #96–#99, #100, #113`)
- **Sensors & DSP (`#14, #38, #98`):** Full `getSensorList()` discovery with noise-floor/achieved-rate stats, tilt-compensated Compass, Bubble Level, Lux vs. Brightness curve, Barometer altitude, FFT vibration spectrogram, mic dBFS spectrum (calibration offset), bounded CSV recording.
- **GNSS & BLE (`#71, #75`):** `GnssStatus` skyplot (GPS, GLONASS, Galileo, BeiDou, NavIC, QZSS), `C/N0` bars, TTFF timing, raw `GnssMeasurement` logging; BLE beacon scanner (no `neverForLocation`, pseudonymized IDs, screen-on explicit sessions).
- **Media, GPU, Camera & Silicon (`#18–#21, #25, #53, #61, #68, #74, #76, #80, #99, #113`):** Camera2 sub-cams/RAW/OIS/120–240fps; `MediaCodecList` matrix + Widevine level (no stored device ID); EGL/OpenGL/Vulkan caps + HDR10/HLG/Dolby Vision/cutout/foldable posture + Material You contrast (`#113`); Dual-SIM/eSIM; USB/OTG/MIDI/haptic primitives; NNAPI/LiteRT & AES/SHA-256 benchmarks.
- **Active Utilities & Companion (`#32, #39, #42, #65, #96–#97, #100`):** Copy-strip-verify EXIF GPS (re-parse output, warn if `ACCESS_MEDIA_LOCATION` redacted); URL tracker stripper (never auto-open); ZXing QR / `CertificateFactory` X.509 / Nimbus JWT (decoded ≠ verified); `Choreographer` FPS & multitouch grid (edge zones *not testable*); SSRF-safe HTTP redirect inspector; redacted support bundles; Ktor Netty/Jetty **TLS** companion (not CIO) with QR-fragment pairing; typed `Binder.getCallingUid()` Tasker/Termux contract; self-telemetry DB/WAL health page.

### Pass 7 — App Lockout, Time Limits & Cross-Device TOTP Unlock
- **Rule Types & Budgets:**
  - **Daily / Weekly Time Limits:** Per-app or per-category budgets (e.g., Games `0m` / Social `45m/day`), custom reset hour.
  - **Combined / Pooled Category Budgets:** Pool all apps in a category/group (e.g., **All Games combined ≤ 60m/day** — 35m in Game A + 25m in Game B exhausts the shared pool and locks *every* game in the pool together). Auto-detect games via `ApplicationInfo.category == CATEGORY_GAME` with manual add/remove overrides.
  - **Scheduled Lockout Windows:** Fixed day/time blocks (*Work*, *Sleep*, *Study*).
  - **Burst & Launch Caps:** Cooldown after rapid opens (e.g., `>6 launches in 15m → 20m lock`) or continuous session limits.
  - **Data/Hotspot-Triggered Locks:** Automatically lock heavy streaming/game apps when Mobile Data crosses quota threshold or Hotspot is active.
  - **Per-Category Profiles:** Free access for productive apps, mindful friction delay (10s countdown + reason prompt) for social apps, and **OTP-required** hard lock for games.
- **Layered Enforcement (`T1–T2`):**
  - `T1` **UsageStats + Lock Screen / Overlay:** Works without Shizuku (`PACKAGE_USAGE_STATS` + `SYSTEM_ALERT_WINDOW`).
  - `T1` **Accessibility Foreground Watcher:** Near-instant (`<100 ms`) window-change redirect (opt-in, F-Droid friendly).
  - `T2` **Shizuku `pm suspend --user 0 <pkg>`:** OS-level suspension (survives OmniMonitor closing; strict protected-package blocklist for launcher, dialer, SMS, Settings, WebView, Shizuku, OmniMonitor).
- **Cross-Device TOTP Unlock (RFC 6238, 100% Offline):**
  - Generates a 160-bit random secret displayed **once** as an `otpauth://totp/...` QR code to scan on another device (second phone, tablet, laptop, or trusted person's authenticator app), then stores the secret encrypted in **Android Keystore**.
  - **Timed Unlock Pass:** Valid 6-digit code (`HMAC-SHA1`, ±1 step drift tolerance) grants a temporary unlock (`15m`, `30m`, `1h`), then auto re-locks / re-suspends.
  - **Strict TOTP Mode:** Optionally require the other device's OTP even to *edit, pause, or delete* a lockout rule or raise a daily limit.
  - **Hardening & Recovery:** Clock-skip bypass guard (anchor active lockouts to `elapsedRealtimeMs` + `BOOT_COUNT`), replay guard (reject same 30s code twice), brute-force cooldown (5 wrong attempts → 5m lockout), one-time backup recovery codes stored off-device, optional **24-hour time-delayed break-glass** unlock if the second device is lost, and documented `adb shell pm unsuspend <pkg>` recovery.
- **Uninstall & Reinstall Bypass Resistance:**
  - **Game/App Reinstall:** Persist consumed time inside OmniMonitor's own `lock_pool_usage(ruleId, cycleKey, packageName, usedMs)` table (so uninstalling/reinstalling a game never resets the pool budget). On reinstall (detected via `getChangedPackages()` + `CATEGORY_GAME` auto-match), **immediately re-apply the active lock / `pm suspend`** and log `REINSTALLED_WHILE_LOCKED` into `device_events`.
  - **OmniMonitor Uninstall Guard (Opt-In `T1`):** Offer optional **Device Administrator** (`BIND_DEVICE_ADMIN`) protection while Strict Mode is active so Android blocks casual uninstallation until explicitly deactivated; log any deactivation/permission-revocation attempt.
  - *(Honest limit: on a non-rooted, non-Device-Owner phone, Device Admin + Strict TOTP stops casual bypasses and creates clear audit trails, though physical `adb` or Safe Mode can still remove the app.)*
- **Room Tables & Timeline Integration:**
  - `lock_rules(id, name, poolMode, targetsJson, ruleType, limitValue, scheduleJson, enforcementMode, otpRequired, strictOtpForEdits, unlockDurationMs, enabled, lockedUntilUtc, lockedUntilElapsedMs, bootId)`
  - `lock_pool_usage(ruleId, cycleKey, packageName, usedMs, lastUpdatedUtc)`
  - `lock_events(id, ruleId, packageName, eventType, timestampUtc, bootId, elapsedRealtimeMs)` (mirrored to `device_events` for **Between X & Y**).
  - *(Honest limit: on a non-rooted device physically controlled by the owner, this provides strong accountability and friction, not tamper-proof resistance against `adb`.)*

### Pass 8 — Reliability, Self-Audit, Golden-Trace Replay & Release Hardening
- **Golden-Trace Replay & Detector Calibration:** Save real or synthetic `device_events` traces (2G drop, runaway wakeups, failing cable, permission creep, OTP brute-force, pooled game-budget exhaustion) and replay through `IntelligenceEngine` / `CorrelationEngine` to track precision, recall, and false-positive rates in CI.
- **OmniMonitor Self-Audit & Data-Quality Page:** Track OmniMonitor's own permissions, network calls (zero unexpected egress), battery drain (`<2%/day` target), DB/WAL size, collector coverage %, and stale/failed jobs.
- **Security & Parser Hardening:** Fuzz ZIP/APK/ELF/EXIF/QR/TOTP parsers (Jazzer/property tests), verify `allowBackup="false"` + `data_extraction_rules.xml` restore exclusion, verify encrypted backup rollback & wrong-passphrase/corrupt-tag rejection.
- **CI, Multi-API Matrix & Release Engineering:**
  - `.github/workflows/ci.yml`: automated `testDebugUnitTest`, `lintDebug`, Room migration verification, and license/SBOM checks on every commit.
  - **Multi-API Test Matrix:** Add emulator verification for **API 29** (`minSdk`) and **API 36** (`targetSdk`) alongside the **Moto G34 5G (Android 15)** hardware baseline.
  - **First-Run & Visual Polish:** Custom adaptive/monochrome `ic_launcher`, `strings.xml` i18n extraction, and resumable guided setup wizard.
  - **Signing & Reproducibility:** Document release keystore custody/backup, `dependenciesInfo` disabled, Gradle dependency locking + SBOM (`GPL-3.0-only`), dual-path `diffoscope` reproducibility check, and signed `v1.0` APK + F-Droid metadata.

---

## 7. Audited Pass 7 Architecture (`MIGRATION_4_5`) & Intelligence `#114–#132`

### Three-System Separation
- **OmniMonitor Observer:** Measures the device and preserves trustworthy historical evidence (`collector_coverage`, `device_events`, specialized tables).
- **OmniMonitor Intelligence (`#101–#132`):** Correlates events, forecasts anomalies, and reports uncertainty via the **Measurement Confidence Engine** (*Directly measured, System-reported, Derived, Estimated, Inferred, Unavailable*).
- **OmniMonitor Accountability:** Enforces user-defined commitments, pooled budgets, scoped authorizations, and recovery policies—decoupled so losing Shizuku, Accessibility, or a Keystore key *never* corrupts the usage ledger.

### `MIGRATION_4_5` Tables (Retaining All `v4` Tables)
- **`lock_rules`:** UUID `rule_id`, `pool_mode`, stable `pool_key`, `package_name`, `android_user_serial`, `category`, `classification_source` (`AUTO_GAME`, `USER_GAME`, `GAME_LAUNCHER`, `GAME_STREAMING`, `EXCLUDED`), `daily_limit_ms`, `weekly_limit_ms`, `burst_limit_ms`, `launch_limit`, `schedule_spec`, `enforcement_tier`, `strict_totp`, `timezone_id`, `revision`, `deleted_at_wall_ms`.
- **`lock_usage_journal` (Authoritative Source of Truth):** `journal_id`, unique `source_event_id` (idempotency), `pool_key`, `package_name`, `android_user_serial`, `cycle_key` (e.g. `daily:Asia/Kolkata:2026-12-24`), `delta_ms`, `observed_wall_ms`, `observed_elapsed_ms`, `boot_count`, `attribution`.
- **`lock_pool_usage` (Materialized Aggregate):** Composite PK `(pool_key, cycle_key, package_name, android_user_serial)`, `used_ms`, `foreground_ms`, `visible_ms`, updated atomically inside the same Room transaction as `lock_usage_journal`.
- **`lock_events` (Hash-Chained Audit Stream):** `event_id`, `rule_id` (`ON DELETE SET NULL`), `pool_key`, `event_type`, `package_name`, `android_user_serial`, `event_wall_ms`, `event_elapsed_ms`, `boot_count`, `actor`, `authorization_method` (`LOCAL_TOTP`, `RECOVERY_CODE`, `PARTNER_APPROVAL`, `DELAYED_BREAK_GLASS`, `GOAL_EARNED`, `SCHEDULED_UNLOCK`), `enforcement_tier`, `enforcement_result` (`REQUESTED`, `EXECUTED`, `VERIFIED_ACTIVE`, `REJECTED`, `UNSUPPORTED`, `PERMISSION_LOST`, `UNKNOWN`), `previous_event_hash`, `event_hash`.
- **`totp_config` (Singleton `config_id = 1`):** `enabled`, `algorithm` (`SHA1`/`SHA256`), `digits`, `period_seconds`, Keystore-wrapped `encrypted_secret` + `encryption_iv` + `keystore_alias`, `key_security_level`, `last_accepted_step` (atomic replay guard), `failed_attempts`, `cooldown_until_elapsed_ms`, `cooldown_boot_count`, `key_invalidated`.
- **`totp_recovery_codes`:** `recovery_id`, unique HMAC `code_hash`, `created_at_wall_ms`, `consumed_at_wall_ms`, `revoked`.

### Extra Pass 7 Expansions & Break-Glass Policy
- **Focus Contracts, Partner Approval Protocol** (signed single-use scope approvals), **Earn-Time System** (separate reward ledger), **Scheduled Auto-Unlocks** (DST-safe), **Multi-Window / PIP Attribution**, **Unlock Receipts**, **Rule Tamper Journal**, and **Focus Debt**.
- **24h Break-Glass State Machine:** `REQUESTED → WAITING → (REBOOT DETECTED → conservative restart without trusting clock-forward jumps) → ELIGIBLE → COMPLETED`. Never erases historical usage.
- **Honest Enforcement Boundaries:** `pm suspend --user 0` is verified (not assumed); ordinary `DeviceAdminReceiver` is *not* advertised as uninstall-proof protection.

### Intelligence Expansion (`#114–#132`) & Subsystems
- **New Modules:** `#114` Usage spikes + battery drain, `#115` Network handovers + app latency, `#116` Wakeup bursts + notifications, `#117` Thermal throttling + CPU workload, `#118` Storage churn + crashes, `#119` DNS anomalies + VPN transitions, `#120` Cellular degradation + battery, `#121` Permission changes + coverage, `#122` TOTP attempts + lockout changes, `#123` Package replacement + accounting continuity, `#124` Reboot + clock-integrity anomalies, `#125` Focus commitments + actual usage, `#126` Charger fingerprints + thermal, `#127` GNSS + cellular signal, `#128` Sensor availability + app lifecycle, `#129` DB growth + event volume, `#130` Enforcement degradation + policy compliance, `#131` Background restrictions + missed observations, `#132` Multi-window usage + attention attribution.
- **5 Cross-Cutting Subsystems:** Device Reliability Graph, Digital Wellbeing Evidence Engine, Device Integrity Timeline, Measurement Confidence Engine, Self-Healing Collector Supervisor.

### 7.1 Canonical Pass 7 Refinements (Final Audit Lock-In)
- **Threat Model Levels (Shown in UI via Live Lock Strength Badge):**
  - `L1 Impulse` (relaunch, reboot, reinstall game, change clock) → **Prevent**.
  - `L2 Deliberate` (force-stop, revoke permissions, safe mode, clone app, second profile) → **Resist where Android allows, detect where possible**.
  - `L3 Owner with computer` (ADB unsuspend, clear data, factory reset) → **Log when evidence survives; never claim prevention**.
- **6 Mandatory Pre-Enforcement Fixes:**
  1. **Single Monotonic Timer Primitive (`lock_timers`):** Persist `(scope_key, kind, state, remaining_ms, anchor_elapsed_ms, boot_count, anchor_network_ms)` checkpointed every 60s. Within one boot subtract `nowElapsed - anchorElapsedMs`; across reboot subtract only `nowElapsed` (proven powered-on time). Locks/break-glass use conservative bias; **unlock passes end on reboot**.
  2. **Stranded-Suspension Journal (`lock_suspensions`):** Track `(user_serial, package_name, suspender, state, updated_at_ms)` (`com.android.shell` vs root — Android 11+ requires matching identity to lift). Verify real state via `ApplicationInfo.FLAG_SUSPENDED`. Provide **Release All OmniMonitor Locks** and display the `adb shell pm unsuspend` recovery command on the recovery sheet.
  3. **Single `authorizeLoosening()` Gate:** Every entry point (UI, widget, receiver, Tasker, Web Companion, backup restore) routes loosening changes through one gate. Backup restore **merges** lock state (`max(used_ms)`, `max(last_accepted_step)`, longer lock, union events) so older backups never weaken locks.
  4. **Room `MIGRATION_4_5` Cleanliness:** Omit SQL `CHECK` constraints and partial indexes so fresh and migrated Room schemas match identically under `MigrationTestHelper`. Add `lock_rule_members`, `lock_timers`, and `lock_suspensions`; use `package_name = '*'` / `user_serial = -1` for the pool's union-of-visible-intervals time.
  5. **Trusted Time & Pinned `zone_id`:** Use `SystemClock.currentNetworkTimeClock()` (API 33+, guarded) → GNSS time → stored anchor + `elapsedRealtime`. Never shorten a lock or reset a cycle on wall-clock change alone.
  6. **Safety & Deadlock Guards:** Refuse to add the authenticator app to any locked pool; offer **Partner Mode** (`FLAG_SECURE` enrollment), **Asymmetric Friction** (tightening instant, loosening delayed/OTP), **Drill Mode** (rehearse on a harmless app before Strict Mode), **10/5/1-min warnings + 2-min save grace**, **NFC/printed QR token**, **API 37 `MemoryLimiter` dual match** (`REASON_OTHER` + reason `17`), and optional **Device Owner (`dpm set-device-owner`)** as a separate `T2+` opt-in tier.
- **RFC 6238 Test Vectors (SHA-1, `12345678901234567890`, 6 digits):** `T=59 → 287082`, `T=1111111109 → 081804`, `T=1234567890 → 005924`.
- **Safe & Non-Interference Guarantee (Calls & Daily Essentials):**
  - Dynamically resolve and **hard-block** from *every* lockout rule, overlay, Accessibility redirect, and `pm suspend`: default Dialer, In-Call UI / Telecom / Emergency dialer, SMS/Messaging, Launcher, Keyboard/IME, Settings, System UI, Package Installer, Permission Controller, WebView, active VPN, Device Admins, Accessibility services, Authenticator app, Shizuku, and OmniMonitor.
  - **Auto-Yield During Calls:** Whenever `CALL_STATE_RINGING` or `CALL_STATE_OFFHOOK` is active, immediately hide any lock overlay/prompt so incoming and outgoing calls are never blocked or delayed.
  - **Daily Essentials Untouched:** Clock/Alarms, Camera, Maps/Navigation, Calendar, and Banking/UPI/2FA apps are never auto-added to any pool.
- **Browser & Web-Game Bypass Resistance:**
  - **Gaming Domain Pack in `LocalFirewallVpnService`:** Optional DNS blocklist toggle (`poki.com`, `crazygames.com`, `now.gg`, `krunker.io`, cloud-gaming hosts) that activates automatically when the Games pool is exhausted. *(Honest limit: in-browser DoH can bypass UDP/53 interception in a block-only VPN, and Android allows one active VPN.)*
  - **Opt-In Browser Address-Bar Watcher (`T1` Accessibility):** Inspects only the URL bar node of supported browsers (Chrome, Brave, Firefox, Edge — never page content or passwords) to trigger the Lock/OTP screen on blocked game domains, including Incognito tabs.
  - **Cloud-Gaming & Mini-Game Presets:** One-tap presets to add cloud-gaming apps, emulators, or mini-game hosts into the Games pool while keeping your main browser available for everyday use.
  - **PWA / WebAPK & Instant Play Matching:** Match standalone browser-installed game WebAPKs/Custom Tab wrappers and Play Store *"Try Now"* instant games by package/intent metadata and origin label so they count toward the Games pool.
- **Session Polish, Notifications & Clear Lock Feedback:**
  - **Locked-Game Notification Suppression & Clean Stop:** Use `NotificationListenerService` to snooze/cancel notifications from locked games until reset or unlock (never touching calls/messages/essentials), with optional Shizuku `am force-stop` after a one-time 2-min save grace before `pm suspend`.
  - **All-Visible-Windows Lock Check & PiP Control:** Inspect all visible windows (split-screen, freeform, PiP) rather than only the top focused package, optionally set `PICTURE_IN_PICTURE` app-op to `ignore` via Shizuku while locked (restored on unlock), and always show the exact trigger reason, next reset time, and remaining cooldown/break-glass status.
- **Audited Hardening Rules (Pass 7 Additions):**
  - **PiP App-Op Journal:** Before changing `PICTURE_IN_PICTURE` app-op via Shizuku, journal the exact prior mode (`default`/`allow`/`ignore`) alongside `lock_suspensions`; restore the exact prior mode on unlock and include restoration in **Release All OmniMonitor Locks** and the ADB recovery sheet.
  - **Durable Save-Grace & Continuous-Session Cooldown:** Key the one-time 2-min save grace to `(ruleId, cycleKey)` (pinned `zone_id` + trusted time, checkpointed, never reset on `MY_PACKAGE_REPLACED` or reboot). Add a 3–5 min gap-forgiveness window to optional max continuous-session timers so quick close/reopen cannot reset them; persist cooldowns in `lock_timers`.
  - **Screen-Off, Keyguard & DND Honesty:** Pause open segments immediately on `!PowerManager.isInteractive()` or `KeyguardManager.isKeyguardLocked()` (plus calls) and reconcile with `UsageStatsManager`. Check `NotificationManager.getCurrentInterruptionFilter()` when firing 10/5/1-min warnings; use a non-focusable overlay pill if armed, else log `WARNING_SUPPRESSED`.
  - **Notification Snooze & Opt-In `am force-stop`:** Prefer `snoozeNotification` over destructive `cancelNotification`, re-apply on `onListenerConnected()` for locked non-protected packages, gate `am force-stop` behind explicit opt-in after grace expires, and log `FORCE_STOPPED` in `lock_events`.
  - **PWA / Instant Play Honesty:** Treat WebAPK (`org.chromium.webapk.*`) and Play Store Instant Apps matching as best-effort heuristics with user confirmation; never auto-lock Chrome or `com.google.android.gms`.
  - **Custom Reset Hour, Rollover & Rest-Day Pass:** Pin `(zone_id, reset_hour)` on the rule; treat earlier cycle resets or enabling rollover (default: **no rollover**; if enabled, capped) as loosening via `authorizeLoosening()`, and test 23h/25h DST days. Make rest-day/vacation/sick-day passes bounded, single-use, OTP/partner/break-glass gated, and logged without altering rule limits.
  - **Clock-Skew Hint, Profiles & Silent-Failure Alert:** On pairing/failure, compare `SystemClock.currentNetworkTimeClock()` (API 33+) and adjacent steps (`±1`) to hint at clock drift without widening validation past `±1`. Surface `COVERAGE_LIMITED` (*"This profile only"*) for OEM App Clones / Secure Folder / Work Profiles at `T0`. Alert via `MonitorRuntime` heartbeat + `ApplicationExitInfo` + periodic WorkManager check when Accessibility or Usage Access drops (`PROTECTION_DEGRADED`).
  - **Partner Digest & QS Tile/Widget:** Scope Partner Mode exports strictly to `lock_events` + `lock_pool_usage` aggregates for pool members with preview and CSV formula neutralization. Refresh QS tiles/widgets on `onStartListening()`, show `STALE` age, use `PendingIntent` on API 34+, and require `unlockAndRun` for anything beyond read-only status or tightening.
- **Execution Order (Reordered — Game Lockout & Anti-Reinstall First):**
  1. **Sprint A2 Verification & Commit** (finish paused build/test verification on Moto G34 5G).
  2. **Pass 7A — Game Lockout Mechanics & TOTP (ASAP):** `MIGRATION_4_5` (`lock_rules`, `lock_rule_members`, `lock_pool_usage`, `lock_events`, `lock_timers`, `lock_suspensions`, `totp_config`, `totp_recovery_codes`), `authorizeLoosening()` gate, union pooled Games budget (`('*', -1)`, `CATEGORY_GAME` + manual overrides, pinned `zone_id`), `T1` overlay/Accessibility + `T2` `pm suspend` journal & recovery sheet, Keystore-wrapped RFC 6238 TOTP (with exact vector tests, replay/brute-force guards, timed passes, Asymmetric Friction, Drill Mode, 10/5/1-min warnings).
  3. **Pass 7B — Uninstall / Reinstall Bypass Resistance (Immediately Next):** `(user_serial, package_name, signer_sha256)` identity tracking, startup/reboot full diff + runtime `ACTION_PACKAGE_*` receiver + `getChangedPackages()`, instant re-lock/re-suspend on reinstall preserving `lock_pool_usage` (`REINSTALLED_WHILE_LOCKED`), opt-in `T1` Device Admin (`BIND_DEVICE_ADMIN`) friction, and recovery-tested `T2+` Device Owner path.
  4. **Remaining Sprints:** `B1 → B2 → C1 → C2 → C3` → **Depth Passes 1–6 & 8**.
  - Do not enable Strict Mode until recovery passes on Moto G34 5G.

## 8. Research-Backed UI Overhaul v2 — "Calm Instrument Panel" (U1–U5)

Based on 3 research cycles across Material 3 Expressive (`material.io`), dark-mode/OLED contrast guidelines, grouped-list vs. card-soup design playbooks, live-metrics typography (`tnum`), 100-feature IA patterns, and reference apps (GlassWire, AccuBattery, Battery Guru, One Sec, ScreenZen, Opal), plus a live audit of OmniMonitor's 15 UI files (4,195 lines, 100 raw cards, 0 animations, 0 custom typography/shapes).

- **Compose BOM Reality (`2024.12.01`):** Do **not** force a risky M3 `1.5.0+` BOM bump mid-overhaul. Implement M3 Expressive principles in lightweight custom tokens (`OmniMotion`, `OmniColors`, `OmniSemanticColors`, `OmniType`, `OmniShapes`).
- **Dark Mode & Color Strategy:** Default dark theme is **deep charcoal (`#0F1114`)** with M3 tonal surface containers (`surfaceContainerLowest` → `surfaceContainerHigh`), desaturated primary accent, and **10% semantic color budget** (green=nominal, amber=degraded/grace/throttled, coral/red=locked/critical, muted/dashed=unavailable/OEM-restricted — always paired with icon + text). **True AMOLED Black (`#000000` + softened `#E6E8EB` text)** is an **opt-in** theme option alongside `System` / `Light` / `Dark` + `Dynamic Color`.
- **Typography & Motion:** Enable `fontFeatureSettings = "tnum"` (tabular lining numerals) on every live metric, timer, byte count, and chart readout; reserve monospace for raw DNS/TLS/diff outputs and package IDs. Add **two spring families (`OmniMotion`)**: underdamped *spatial* springs (size/offset/rings/bars) and critically damped *effects* springs (alpha/color/fades, zero overshoot). Add haptics on chart scrubbing and preset changes.
- **Kill Card Soup (100 → ~25 containers):**
  - Hero zone (`surfaceContainerHigh`) → top single KPI/ring.
  - 2×2 Bento Micro-Grid (`surfaceContainer`) → glanceable metrics with ≥48dp hit targets and tap-to-open **Bottom Sheet** drill-downs.
  - Grouped Lists (`surfaceContainerLow`) → repeated rows inside **one container** with hairline dividers and trailing `StatusPill`s.
- **Execution Phases (Zero Core Logic Changes):**
  1. **U1 — Design Tokens & Theme v2:** `OmniColors`, `OmniSemanticColors`, `OmniType` (`tnum`), `OmniShapes`, `OmniMotion`, and theme/AMOLED/Dynamic Color toggles in `SettingsScreen`.
  2. **U2 — Shared UI Kit & Charts v2:** `HeroMetricCard`, `BentoTile`, `GroupedSection`, `StatusPill`, `OmniEmptyState`, `SegmentedPillTabs`, upgraded `ProLineChart` (gradient fill, gridlines, Y-axis labels, crosshair tooltip, haptics, stale/gap hatching), and true `SquarifiedTreemap` (consider **Vico** later if multi-series pinch-zoom charts are needed).
  3. **U3 — Global Shell & Dashboards:** `MainActivity` (Outlined → Filled active bottom-nav icons, collapsing `LargeTopAppBar`, prominent search/command-palette trigger), `Today` (Health Ring + 2×2 Bento + GlassWire-style scrubbable "Between X & Y" strip + collapsible signals), `Network`, `Device`, and `Tools`.
  4. **U4 — Flagship Screens:** `LockoutScreen` + `LockedAppActivity` (AccuBattery-style radial budget ring, One Sec breathing pause with calm guilt-free copy, segmented OTP boxes, real app icons, collapsible `Guard Readiness` strip), `TimelineScreen` (scrubbable spike replay), and `DiagnosticsHubScreen` (`ScrollableTabRow` / pill tabs).
  5. **U5 — Modularize & Verify:** Split `CategoryScreens.kt` (1,071 lines) into per-domain files, add `animateContentSize`/`AnimatedContent` polish, TalkBack list alternatives, and Moto G34 5G screenshot verification (Light + Charcoal Dark + AMOLED).

## 9. Active UX / Action Engine (A1–A5 — Passive Reader → Actionable Co-Pilot)

Turns OmniMonitor's existing disconnected muscles (`IntelligenceEngine`, `AutomationRulesEngine`, `CommandPaletteSheet`, `OmniWidgetProvider`, `LockoutTileService`, `LiveMonitorTileService`) into a decision-first product:

- **A1 — Actionable Insight Cards (`Next Best Action`):** Every `IntelligenceEngine` insight packages **What happened → Why it matters → 1–2 inline buttons** (e.g., Data spike → `[Block in Firewall]` / `[Open Dossier]` / `[Mute 24h]`; Battery drain → `[Restrict / App Info]`; Storage bloat → `[Clean Preview]`; Dead zone → `[Log Note]`; New sideload → `[Review & Add to Games]`; Permission revoked → `[Grant Now]`).
- **A2 — Action-Oriented Command Palette:** Upgrade `CommandPaletteSheet` from navigation-only to executable verbs (`focus`, `block`, `mark`, `export`, `hud`, `probe`, or app names → instant Lock Games, Drop Timeline Marker, Toggle 1Hz HUD, Export Safe Report, Open Dossier).
- **A3 — Zero-Launch Triage Surfaces:**
  - **Dynamic Launcher Shortcuts (`ShortcutManagerCompat`):** Long-press OmniMonitor icon → *Start Focus*, *Mark Timeline*, *Diagnostics Hub*, *Games Remaining*.
  - **QS Tile "Mark Moment":** One tap stamps a timestamp in `timeline_notes` (edit text later).
  - **Home-Screen Widgets:** **Focus Pool** (remaining min + 1-tap `Lock Now`) and **Live Pulse** (Battery ETA / Data / Health).
- **A4 — Anti-Fatigue Notification Architecture:** Strictly 3 channels — **P1 Action Required** (`IMPORTANCE_HIGH`), **P2 Heads-Up** (`IMPORTANCE_DEFAULT`), **P3 Quiet Digest** (`IMPORTANCE_LOW`/`MIN`, silent). Add deduplication cooldowns, `setGroup()` bundling, 1–2 inline action buttons (`Fix`, `Snooze 15m`, `Dismiss`), and direct contextual deep links.
- **A5 — 1-Tap Automation Recipes & Calm Daily Loop:** Ship 5 one-tap `AutomationRulesEngine` recipes (*Night Guard*, *Data Saver*, *Hotspot Watch*, *New Game Catch*, *Morning/Evening Check-In*). Morning: 3s glance (`All guards active • 60m budget`). Daytime: silent unless threshold triggers. Evening: 1-tap digest (*Time reclaimed*, *Top drain*, graceful streak status).

## 10. Child Mode — "My Space" Shell (C-UI, Guided Autonomy)

When `ChildModePolicy.isChildRestricted(...)` is true, **do NOT transform the phone** (normal launcher, wallpapers, icons, calls, SMS, camera, browser, study apps stay untouched — zero kiosk/kids-launcher stigma). Swap **only OmniMonitor's own in-app shell** from a padlocked admin console into a calm, personal 3-tab experience grounded in Self-Determination Theory and Psychological Reactance research:

- **Tab 1 — `My Day`:** Visual Play Budget Ring (*"42 min left"*), voluntary **Flex Pause** toggle (ending early banks leftover minutes for later inside the same day's hard cap), friendly focus streak badges, and simple battery/storage glance.
- **Tab 2 — `My Plan`:** Real choices inside fixed boundaries — split today's cap across allowed blocks (*20m now + 40m evening*), choose **Break Style** (breathing ring, 2-min stretch, read), or toggle Study Focus early for kudos. Never raises the cap or touches hard Sleep/Study floors.
- **Tab 3 — `Ask / Customize`:** Real personalization (themes, AMOLED, accent colors, greeting/avatar, card order), respectful **"Ask for 15m"** request with reason (*Homework done*, *Finishing level*, *Weekend*) to send/show to Parent phone, and plain-English *"How My Rules Work"* card.
- **Hide Surveillance / Admin Chrome:** Completely hide `DiagnosticsHub`, `Forensics`, `WebCompanion`, `AutomationReceiver`, `Tamper Logs`, `Practice Mode`, `Break-Glass`, and `Role Switch` (never display *"TAMPER DETECTED"*, *"ANTI-BYPASS"*, or *"SUSPENDED BY SHELL"*). Move Parent TOTP unlock behind a quiet long-press on the app title/version (still strictly TOTP/HMAC gated).
- **Calm "Save Point" Flow:** 5-min warning (*"Quest ending soon — good spot to save!"*); at 0 min, soft transition screen with reason, reset time, breathing/stretch option, and **Ask Parent** instead of a harsh red wall.
- **Enforcement Unchanged Underneath:** `ChildModePolicy`, `DeviceOwnerEnforcer`, `ParentCommandEngine`, `pm suspend` / `cmd package suspend`, and anti-reinstall tracking remain strictly active.

## 11. Parent ↔ Child Hardening & Trust Loop (P1–P4)

- **P1 — Harden `ParentCommandEngine.kt`:** Wrap `paired_secret_b32` with Android Keystore (no plaintext `SharedPreferences`), validate `issued <= nowUtcMs + 60_000`, enforce `valueMinutes in 0..1440`, sanitize `ruleId` against `|` / whitespace, add `pairId` / epoch tie-breaker so Parent reinstalls don't cause permanent `REPLAY_REJECTED`, and add signed **`OMNI_REQ1`** (Child → Parent request) + **`OMNI_STAT1`** (Child → Parent status receipt).
- **P2 — QR Pairing & Request/Counter-Offer UX:** Replace manual base32 copy/paste with expiring 2-min QR pairing (manual 6-digit fallback) embedding `{pairId, deviceId, expectedTlsFingerprint, nonce, expiresAtUtc}`. Add **`Ask for 15m`** (`Homework done`, `Finishing level`, `Weekend` + note) → Parent card with **`Approve +15m` / `Counter +5m` / `Not tonight — Talk later`**.
- **P3 — Living Family Agreement & Trust Ladder:** Add **Guided / Transitional / Autonomous** maturity tiers, mutual **Parent Pledge** on the agreement card, voluntary Flex-minute banking, freshness readout (*"Last checked in: 2m ago • Guards OK"*), and a monthly 2-minute check-in prompt.
- **P4 — Optional Home-Wi-Fi P2P Sync (Zero Cloud):** `NsdManager` (`_omnimonitor-sync._tcp.local.`) + `WifiManager.MulticastLock` + **pinned TLS 1.3** certificate fingerprint from the pairing QR, with clear human-readable handshake states and graceful offline fallback.

## 12. Exhaustive Human-Centric QA & Iterative Fix Cycles

After Sections 8–11 are implemented and committed, run repeated **human-simulation QA cycles** on the connected Moto G34 5G (`ZA222KLZL3`) — and automated Compose/unit checks when detached — inspecting **real human interaction**, not just unit test greens:
- Walk every flow across **Standalone**, **Adult Parent**, and **Child "My Space"** roles: onboarding, first-run empty states, permission denied/revoked states, every bottom tab, every Hub/Settings screen, `CommandPalette`, `DiagnosticsHub`, `Timeline` scrubbing, `Lockout` (budget, grace, Save Point, TOTP, recovery, `Ask for 15m`, `OMNI1`/`OMNI_REQ1`/`OMNI_STAT1`), `Focus Streak`, QS tiles, and widgets.
- Test real human edge cases: rapid double-taps, back-button spam, rotation, large font scale (`1.3x`), Light / Charcoal Dark / AMOLED contrast, `TalkBack` labels, cold launch after force-stop, DND enabled, offline mode, and incoming-call overlay yield.
- Log every visual flaw, jitter, dead-end, confusing label, overflow/clip, or crash with severity; fix in small committed slices, re-build, re-verify via `adb` + `uiautomator`/screenshots + `logcat`, and repeat QA cycles until **zero P0/P1 issues and zero unhandled friction items** remain. Only then present the final report.

## 13. Shared App "Adult Session" Flow

For **Shared Phone Mode** where both the adult and child share the same YouTube/Spotify app (and **browser YouTube**: `youtube.com`, `m.youtube.com`, `youtu.be` via `UrlBarGamingWatcher`, without blocking the rest of the browser) on one phone:
- **Status:** Active — ready to implement in the current cycle pipeline.
- **2-Choice Launch Prompt** (shown once per session when opening a shared app, sticky until screen off / idle gap):
  - `Continue (uses budget • Xm left)` — 1 tap, no PIN, counts toward daily quota (hidden/disabled at `0m`).
  - `Adult Session (Quick PIN)` — uncounted session so the adult's usage never drains the child's quota, timeline, or Focus Streak.
- **Duration Options:** **`Until I Close`** (auto-ends when leaving/closing the app), **`Until I Lock`** (auto-ends immediately on `ACTION_SCREEN_OFF`), plus optional safety-net presets (`15m / 30m / 60m`), and a quiet ongoing notification with a 1-tap **`End Adult Session`** button for direct unlocked hand-offs.
- **When Session Ends:** Always **locks/returns the app to the chooser gate** immediately (so an adult's session never silently turns into the child's session). If the child has `0m` left, it stays locked; if they still have time left, they simply tap `Continue (uses budget • Xm left)` (1 tap, no PIN) to start their own counted session.

## 14. User-Driven App Transformation & Friction Elimination (F1–F5)

Grounded in Android Restricted Settings drop-off research (60–80%), blocker churn studies, and line-level code audit:
- **F1 — First-Launch Intent Gate & Live Mode-Switch Fix:** Fix `MainActivity.kt` `initialStartRoute` bug (live-switching `FULL_MONITOR` ↔ `FOCUS_FIRST` must immediately navigate & clear back stack to the new root tab so the bottom bar never breaks). Add a 1-screen skippable Welcome Intent Gate (`onboardingCompleted`) choosing `"Focus & Shared Phone"` vs `"Full Device Monitor"`. Fix `LockoutScreen.kt` hardcoded `accessibilityWatcherEnabled = false` in `ProtectionHealthMonitor.evaluate(...)`.
- **F2 — Value-First Setup & Android 13–16 Restricted Settings Rescue:** Let users set Quick PIN + pick Games/YouTube/Spotify + daily limit *before* requesting permissions. For Accessibility, prime users *before* opening Settings (*"If Android says Restricted, tap OK & come back"*) and on `ON_RESUME` show a visual 3-step guide (`App Info → ⋮ top-right → Allow restricted settings`) + 1-tap `ACTION_APPLICATION_DETAILS_SETTINGS` button. Add a calm `ON_RESUME` rescue banner whenever Accessibility/Usage Access is silently stripped.
- **F3 — Jargon-Free `FOCUS_FIRST` & Masked Quick PIN:** Mask Quick PIN in `LockoutScreen.kt` (`PasswordVisualTransformation` + `KeyboardType.NumberPassword`, matching `SettingsScreen.kt`), offer 1-tap emergency recovery codes on PIN setup, and tuck `T0/T1/T2`, `Shizuku`, `ADB`, `Coverage Ledger`, `Boot Sessions`, and `Web Companion` under a collapsed `Technical & Diagnostics ▾` section when `FOCUS_FIRST` is active.
- **F4 — Section 13 (`Adult Session`) Polish:** Give `Until I Close` a 30–45s brief-switch grace (while `Until I Lock` / `ACTION_SCREEN_OFF` still ends in 0ms), and scope browser YouTube (`youtube.com`/`m.youtube.com`/`youtu.be`) strictly to YouTube URLs without blocking normal browser tabs.
- **F5 — Human Friction QA Pass:** Verify first-60s setup, live mode switch, Restricted Settings rescue, masked Quick PIN, and `Adult Session` on real devices (`ZA222KLZL3` & `RZ8T30YGA8Z`).

## 15. Future Plans — Cross-Device Free Pool & Optional Per-App Caps (Phone + Tablet + Laptop)

- **Status:** Planned (logged for future implementation).
- **1. Free Shared Pool by Default + Optional Per-App Caps:**
  - Every enrolled app/site defaults to **`Free (Pool Only)`** so the user can spend the shared pool budget freely across any chosen apps without per-app restrictions.
  - Optional per-app cap (`perAppCapMs: Long? = null`) can be set per app/site when desired; effective remaining time is `min(poolRemaining, appRemaining)` (or just `poolRemaining` when `perAppCapMs == null`).
  - Unified UI in `LockoutScreen` / `Rules` / `LaunchPromptScreen` showing both pool remaining and any optional per-app cap.
- **2. Multi-Device CRDT Shared Pool Sync (Phone + Tablet + Laptop):**
  - Replace last-writer-wins status totals with a **CRDT per-device usage vector**: `(cycleKey, ruleOrAppKey, deviceId) -> usedMs`, where each device only increments its own monotonic counter and total usage is `sum(usedMs across all devices)` — commutative, idempotent, and safe across offline periods.
  - Config changes (pool budget, enrolled apps, optional per-app caps) carry a signed `configVersion` so configuring on any owner-unlocked device updates all paired devices.
- **3. Transport & Laptop Companion:**
  - End-to-end encrypted (`AES-GCM` + HMAC using the pairing key) **`ntfy` SSE** + local LAN/Tailscale sync so Phone (4G/5G), Tablet (Wi-Fi), and Laptop (Wi-Fi/Ethernet) stay synchronized in near-real time with zero central proprietary server.
  - Lightweight **Laptop daemon/tray companion** (Linux/Windows/macOS) tracking active window/browser domain, publishing its own `(deviceId, usedMs)` CRDT deltas, and enforcing pool/cap lockouts & 5m/1m break warnings on the laptop.

## 16. Future Plans — Developer & Remote Recovery Escape Hatches

- **Status:** Planned (logged for future implementation).
- **1. Time-Delayed "Forgot Everything" Cooling-Off Reset (72h / 7-Day):**
  - On the Owner Unlock screen only, allow requesting a time-delayed reset when PIN, TOTP, and recovery codes are all lost.
  - Track elapsed wait using `TrustedTimeClock` + `BOOT_COUNT` (immune to clock rollbacks), keep a persistent daily alert (`OWNER_RESET_REQUESTED`) cancellable by PIN, and notify any paired Parent phone.
- **2. Remote Asymmetric & Passkey (WebAuthn/FIDO2) Recovery:**
  - **Asymmetric Challenge-Response (Zero-Domain, Offline-First):** Enroll an optional EC P-256 / Ed25519 **public key** on the phone (private key stays off-device on the developer/owner's laptop or password manager). The Owner Unlock screen shows an expiring single-use challenge (`deviceId + nonce + expiry`); signing it remotely produces a one-time recovery token without USB/ADB.
  - **Passkey / Hardware Security Key (Optional `CredentialManager` Upgrade):** Using a static `assetlinks.json` RP ID (e.g., GitHub Pages), support **Cross-Device Passkey (QR + BLE from the parent's personal phone)** or a **FIDO2 hardware key (NFC/USB-C)** — storing only the credential public key on the shared phone and disallowing same-device platform passkeys when the shared phone shares the parent's Google Account.
- **3. Debug-Only `android:testOnly="true"` (`src/debug/AndroidManifest.xml`):**
  - Keep `release` builds fully hardened while setting `testOnly="true"` in `debug` manifests only so `adb shell dpm remove-active-admin` works on test devices during development.
- **4. Remote Laptop/CLI Control for `sharedPhone`:**
  - Allow optional pairing of a developer/parent laptop CLI over E2EE `ntfy` + `OMNI2` signed commands to query health/gap status, grant `+15m` / `LOCK_NOW`, or trigger `OTA_UPDATE` remotely.
- **5. Safe-Mode Auto-Unsuspend Guard (`SelfCrashGuard`):**
  - When `SelfCrashGuard` enters safe mode after a crash loop, automatically unsuspend all previously suspended packages so a bad update never leaves apps greyed out.


