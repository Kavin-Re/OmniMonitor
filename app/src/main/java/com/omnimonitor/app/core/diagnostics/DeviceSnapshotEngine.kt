package com.omnimonitor.app.core.diagnostics

data class PackageSnapshotEntry(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val isSystem: Boolean
)

data class DeviceSnapshot(
    val name: String,
    val timestampUtc: Long,
    val batteryPercent: Int,
    val freeStorageMb: Long,
    val packages: List<PackageSnapshotEntry>
)

data class DeviceSnapshotDiff(
    val fromName: String,
    val toName: String,
    val addedPackages: List<PackageSnapshotEntry>,
    val removedPackages: List<PackageSnapshotEntry>,
    val upgradedPackages: List<Pair<PackageSnapshotEntry, PackageSnapshotEntry>>,
    val batteryDelta: Int,
    val freeStorageDeltaMb: Long
)

object DeviceSnapshotEngine {
    fun diff(older: DeviceSnapshot, newer: DeviceSnapshot): DeviceSnapshotDiff {
        val oldMap = older.packages.associateBy { it.packageName }
        val newMap = newer.packages.associateBy { it.packageName }

        val added = newer.packages.filter { it.packageName !in oldMap }
        val removed = older.packages.filter { it.packageName !in newMap }
        val upgraded = newer.packages.mapNotNull { newPkg ->
            val oldPkg = oldMap[newPkg.packageName]
            if (oldPkg != null && newPkg.versionCode != oldPkg.versionCode) {
                oldPkg to newPkg
            } else null
        }

        return DeviceSnapshotDiff(
            fromName = older.name,
            toName = newer.name,
            addedPackages = added,
            removedPackages = removed,
            upgradedPackages = upgraded,
            batteryDelta = newer.batteryPercent - older.batteryPercent,
            freeStorageDeltaMb = newer.freeStorageMb - older.freeStorageMb
        )
    }
}
