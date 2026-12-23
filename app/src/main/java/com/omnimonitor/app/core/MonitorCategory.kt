package com.omnimonitor.app.core

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.DeveloperBoard
import androidx.compose.material.icons.outlined.GpsFixed
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.ui.graphics.vector.ImageVector

enum class MonitorCategory(
    val route: String,
    val title: String,
    val subtitle: String,
    val inspiration: String,
    val icon: ImageVector
) {
    NETWORK_DATA(
        route = "network_data",
        title = "Data & Speed",
        subtitle = "Mobile/Wi-Fi usage, rolling averages & live speed",
        inspiration = "Data Monitor + Continuous Data Usage + DataStats",
        icon = Icons.Outlined.DataUsage
    ),
    SCREEN_TIME(
        route = "screen_time",
        title = "App Usage",
        subtitle = "Screen time, app sessions & launch history",
        inspiration = "Screen Time + UsageDirect+",
        icon = Icons.Outlined.Schedule
    ),
    STORAGE(
        route = "storage",
        title = "Storage",
        subtitle = "Partition breakdown & directory treemap",
        inspiration = "DiskUsage",
        icon = Icons.Outlined.Storage
    ),
    CPU_RAM(
        route = "cpu_ram",
        title = "CPU & RAM",
        subtitle = "Core load, memory pressure & top processes",
        inspiration = "AnotherMonitor",
        icon = Icons.Outlined.Memory
    ),
    BATTERY(
        route = "battery",
        title = "Battery & Power",
        subtitle = "Health, voltage, temperature & current draw",
        inspiration = "Battery Monitor",
        icon = Icons.Outlined.BatteryChargingFull
    ),
    PRIVACY(
        route = "privacy",
        title = "Permissions & Privacy",
        subtitle = "Dangerous permissions & app audit",
        inspiration = "App Manager + TrackerControl",
        icon = Icons.Outlined.Security
    ),
    FIREWALL(
        route = "firewall",
        title = "Firewall & Packets",
        subtitle = "Local VPN filter & per-app network rules",
        inspiration = "PCAPdroid + Rethink + NetGuard",
        icon = Icons.Outlined.Shield
    ),
    NOTIFICATIONS(
        route = "notifications",
        title = "Notifications",
        subtitle = "Interruption frequency & notification log",
        inspiration = "Notification History",
        icon = Icons.Outlined.NotificationsActive
    ),
    RADIO(
        route = "radio",
        title = "Radio & Signal",
        subtitle = "Wi-Fi RSSI/link speed & cellular telemetry",
        inspiration = "Network Survey",
        icon = Icons.Outlined.CellTower
    ),
    SYSTEM_LOGS(
        route = "system_logs",
        title = "System Logs",
        subtitle = "Live logcat stream & diagnostics",
        inspiration = "LogFox + Logcat Reader",
        icon = Icons.Outlined.Terminal
    ),
    SENSORS(
        route = "sensors",
        title = "Sensors",
        subtitle = "Accelerometer, gyro, light, pressure & thermals",
        inspiration = "phyphox",
        icon = Icons.Outlined.Sensors
    ),
    HARDWARE_INFO(
        route = "hardware_info",
        title = "Device & Thermals",
        subtitle = "SoC, display Hz, kernel & thermal throttling",
        inspiration = "ZeroDroid + DevCheck",
        icon = Icons.Outlined.DeveloperBoard
    ),
    BLUETOOTH_RF(
        route = "bluetooth_rf",
        title = "Bluetooth & RF",
        subtitle = "Bluetooth state, BLE/LE Audio, NFC & UWB",
        inspiration = "ZeroDroid",
        icon = Icons.Outlined.Bluetooth
    ),
    GNSS_LOCATION(
        route = "gnss_location",
        title = "GPS & GNSS",
        subtitle = "Location providers, fix accuracy & altitude",
        inspiration = "Network Survey + ZeroDroid",
        icon = Icons.Outlined.GpsFixed
    )
}
