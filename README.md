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

1. Open this folder in **Android Studio** (AGP 8.7.3, Kotlin 2.1.0, compileSdk 35, minSdk 26).
2. Let Android Studio sync Gradle and install the Android SDK Platform 35 if prompted.
3. Run on a physical device or emulator.
4. Grant optional special permissions in-app (Usage Access, Notification Access, All Files Access, VPN) as prompted per category.
