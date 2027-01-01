# OmniMonitor

A unified, privacy-first Android device & app telemetry suite (Kotlin + Jetpack Compose + Material 3) combining 11 monitoring categories inspired by F-Droid open-source apps.

## Categories Included

1. **Data & Speed** (`NetworkTelemetry`) — Live rx/tx speeds (`TrafficStats`), 24h Wi-Fi/Mobile totals, rolling hourly averages, and per-app data breakdown (`NetworkStatsManager`).
2. **App Usage / Screen Time** (`ScreenTimeTelemetry`) — 24h foreground usage duration and per-app screen time (`UsageStatsManager`).
3. **Storage** (`StorageTelemetry`) — Internal storage breakdown (`StatFs`) and top-level directory sizes.
4. **CPU & RAM** (`CpuRamTelemetry`) — Live CPU utilization (`/proc/stat`), load averages (`/proc/loadavg`), and memory pressure (`ActivityManager.MemoryInfo`).
5. **Battery & Power** (`BatteryTelemetry`) — Level, charging status, health, temperature, voltage, and instantaneous current (`BatteryManager`).
6. **Permissions & Privacy** (`PrivacyAuditor`) — Installed app audit highlighting dangerous permissions (`PackageManager`).
7. **Firewall & Packets** (`LocalFirewallVpnService`) — Local `VpnService` per-app traffic blocker.
8. **Notifications** (`NotificationHistoryService`) — Real-time notification history collector (`NotificationListenerService`).
9. **Radio & Signal** (`RadioTelemetry`) — Active transport, Wi-Fi RSSI/link speed/frequency, and cellular operator/network type.
10. **System Logs** (`SystemLogReader`) — Live `logcat` viewer (full system logs require `READ_LOGS` via ADB/Shizuku).
11. **Sensors** (`SensorTelemetry`) — Live accelerometer, gyroscope, magnetometer, light, pressure, proximity, and ambient temperature readings (`SensorManager`).

## Building

1. Open this folder in **Android Studio** (AGP 8.7.3, Kotlin 2.1.0, compileSdk 36, minSdk 29).
2. Let Android Studio sync Gradle and install the Android SDK Platform 36 if prompted.
3. Run on a physical device or emulator.
4. Grant optional special permissions in-app (Usage Access, Notification Access, All Files Access, VPN) as prompted per category.

## Releasing

All three apps update themselves from this repository's latest GitHub release (`.github/workflows/release.yml`, `ReleaseUpdater` in `core-common`).

1. Create one signing key and keep a backup. Phones accept updates only from the key of the installed app, so a lost key means that everybody has to reinstall:
   `keytool -genkeypair -v -keystore omni-release.jks -alias omniguard -keyalg RSA -keysize 4096 -validity 10000`
2. In Settings, Environments, create the environment `release` with yourself as required reviewer, and allow only tags `v*` and `master` in it. Add these secrets to it, not to the repository, so that no other job can read them: `OMNI_KEYSTORE_BASE64` (`base64 -w0 omni-release.jks`), `OMNI_KEYSTORE_PASSWORD`, `OMNI_KEY_ALIAS` and `OMNI_KEY_PASSWORD`. Without them the workflow fails and publishes nothing.
3. Add the variable (not a secret), in the same environment or for the repository, `OMNI_CERT_SHA256`: the `SHA256:` line that `keytool -list -v -keystore omni-release.jks -alias omniguard` prints. A release signed with any other key is refused, because no phone could install it as an update.
4. Wait until CI is green on `master`, then push a tag such as `v0.4.0`. A tag such as `v0.4.0-rc1` becomes a prerelease, which phones ignore. The workflow refuses a tag that is not on `master`, not newer than the latest release, already released, or without a green CI run. It builds the APKs without the key, waits for your approval, signs them in a job of its own, and publishes them in a third one. A run by hand does everything except publishing.

Install the first signed release by hand. Debug builds have another key and cannot be updated by a release: save a backup in OmniGuard (Guard, Backup), uninstall the debug build, install the release, and choose `Restore a Backup` on its first screen.

Keep `r8-mappings.zip` of each release. It turns the line numbers of a crash report back into names (`retrace`).

Android will ask for registered developers from 2027 on. An update from an unregistered developer is then refused unless it is installed with ADB or the phone's advanced flow is on. The apps show this in App Updates and stop trying that version.
