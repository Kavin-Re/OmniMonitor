package com.omnimonitor.app.telemetry.storage

import android.os.Environment
import java.io.File
import java.security.MessageDigest

data class LargeFileEntry(
    val name: String,
    val path: String,
    val sizeBytes: Long
)

data class DuplicateGroup(
    val sha256Prefix: String,
    val sizeBytes: Long,
    val paths: List<String>
)

data class StorageCleanerReport(
    val largeFiles: List<LargeFileEntry> = emptyList(),
    val duplicateGroups: List<DuplicateGroup> = emptyList(),
    val scannedFilesCount: Int = 0
)

object StorageCleaner {
    private const val LARGE_FILE_THRESHOLD = 25L * 1024L * 1024L

    fun scanAccessibleStorage(): StorageCleanerReport {
        val root = Environment.getExternalStorageDirectory()
        return scanDirectory(root, maxFiles = 3000)
    }

    fun scanDirectory(root: File, maxFiles: Int = 3000): StorageCleanerReport {
        val large = mutableListOf<LargeFileEntry>()
        val bySize = mutableMapOf<Long, MutableList<File>>()
        var count = 0

        val stack = ArrayDeque<File>()
        if (root.exists()) stack.add(root)

        while (stack.isNotEmpty() && count < maxFiles) {
            val dir = stack.removeFirst()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (count >= maxFiles) break
                if (child.isDirectory) {
                    if (child.name != "Android") stack.addLast(child)
                } else if (child.isFile) {
                    count++
                    val len = child.length()
                    if (len >= LARGE_FILE_THRESHOLD) {
                        large += LargeFileEntry(child.name, child.absolutePath, len)
                    }
                    if (len > 4096L) {
                        bySize.getOrPut(len) { mutableListOf() }.add(child)
                    }
                }
            }
        }

        val duplicates = mutableListOf<DuplicateGroup>()
        bySize.filter { it.value.size > 1 }.forEach { (size, files) ->
            val byHash = files.groupBy { sha256Head(it) }
            byHash.filter { it.key != null && it.value.size > 1 }.forEach { (hash, dupes) ->
                duplicates += DuplicateGroup(
                    sha256Prefix = hash!!.take(12),
                    sizeBytes = size,
                    paths = dupes.map { it.absolutePath }
                )
            }
        }

        return StorageCleanerReport(
            largeFiles = large.sortedByDescending { it.sizeBytes }.take(20),
            duplicateGroups = duplicates.sortedByDescending { it.sizeBytes * it.paths.size }.take(15),
            scannedFilesCount = count
        )
    }

    private fun sha256Head(file: File): String? {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            file.inputStream().use { input ->
                val read = input.read(buf)
                if (read > 0) md.update(buf, 0, read)
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }
}
