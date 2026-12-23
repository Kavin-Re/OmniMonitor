# OmniMonitor — Final Vetted Architecture & Roadmap

> **License:** `GPL-3.0-only` (audit every dependency for strict compatibility; Exodus tracker DB is `ODbL 1.0`).  
> **SDK Configuration:** `minSdk = 29` (Android 10) · `compileSdk = 35` · `targetSdk = 35`  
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
