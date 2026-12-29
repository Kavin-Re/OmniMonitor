package com.omnimonitor.app.telemetry.storage

import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.MediaStore
import com.omnimonitor.app.core.PermissionChecker
import java.io.File

data class StorageNode(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val isDirectory: Boolean
)

data class AppStorageEntry(
    val packageName: String,
    val appName: String,
    val appBytes: Long,
    val dataBytes: Long,
    val cacheBytes: Long
) {
    val totalBytes: Long get() = appBytes + dataBytes + cacheBytes
}

data class MediaCategoryBreakdown(
    val imagesBytes: Long = 0L,
    val videoBytes: Long = 0L,
    val audioBytes: Long = 0L
)

data class StorageSnapshot(
    val totalBytes: Long = 0L,
    val freeBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val topDirectories: List<StorageNode> = emptyList(),
    val mediaBreakdown: MediaCategoryBreakdown = MediaCategoryBreakdown(),
    val topApps: List<AppStorageEntry> = emptyList(),
    val hasMediaPermission: Boolean = false
)

class StorageTelemetry(private val context: Context) {
    fun collectFast(): StorageSnapshot {
        val dataDir = Environment.getDataDirectory()
        val stat = StatFs(dataDir.path)
        val ssm = context.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager
        val total = runCatching {
            ssm?.getTotalBytes(StorageManager.UUID_DEFAULT)?.takeIf { it > 0L }
        }.getOrNull() ?: stat.totalBytes
        val free = runCatching {
            ssm?.getFreeBytes(StorageManager.UUID_DEFAULT)?.takeIf { it >= 0L }
        }.getOrNull() ?: stat.availableBytes
        val used = (total - free).coerceAtLeast(0L)

        val root = Environment.getExternalStorageDirectory()
        val children = root.listFiles()
            ?.map { file ->
                StorageNode(
                    name = file.name,
                    path = file.absolutePath,
                    sizeBytes = computeSizeBounded(file, maxDepth = 2),
                    isDirectory = file.isDirectory
                )
            }
            ?.sortedByDescending { it.sizeBytes }
            ?: emptyList()

        val media = MediaCategoryBreakdown(
            imagesBytes = sumMediaStore(MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
            videoBytes = sumMediaStore(MediaStore.Video.Media.EXTERNAL_CONTENT_URI),
            audioBytes = sumMediaStore(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
        )

        return StorageSnapshot(
            totalBytes = total,
            freeBytes = free,
            usedBytes = used,
            topDirectories = children,
            mediaBreakdown = media,
            hasMediaPermission = PermissionChecker.hasMediaReadPermission(context)
        )
    }

    fun queryTopAppStorage(): List<AppStorageEntry> {
        if (!PermissionChecker.hasUsageStatsPermission(context)) return emptyList()
        return try {
            val ssm = context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val pm = context.packageManager
            val user = Process.myUserHandle()
            val uuid = StorageManager.UUID_DEFAULT
            pm.getInstalledApplications(0)
                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                .mapNotNull { app ->
                    try {
                        val stats = ssm.queryStatsForPackage(uuid, app.packageName, user)
                        AppStorageEntry(
                            packageName = app.packageName,
                            appName = pm.getApplicationLabel(app).toString(),
                            appBytes = stats.appBytes,
                            dataBytes = stats.dataBytes,
                            cacheBytes = stats.cacheBytes
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
                .sortedByDescending { it.totalBytes }
                .take(15)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun sumMediaStore(uri: Uri): Long {
        return try {
            var total = 0L
            val projection = arrayOf(MediaStore.MediaColumns.SIZE)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (idx >= 0) {
                    while (cursor.moveToNext()) {
                        total += cursor.getLong(idx).coerceAtLeast(0L)
                    }
                }
            }
            total
        } catch (_: Exception) {
            0L
        }
    }

    private fun computeSizeBounded(file: File, maxDepth: Int): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        if (maxDepth <= 0) return 0L
        return file.listFiles()?.sumOf { computeSizeBounded(it, maxDepth - 1) } ?: 0L
    }
}
