package com.omnimonitor.app.telemetry.storage

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

data class TwoStageDuplicateGroup(
    val sha256: String,
    val fileSizeBytes: Long,
    val paths: List<String>
)

data class MagicMismatch(
    val fileName: String,
    val declaredExt: String,
    val detectedFormat: String
)

object StorageForensicsDepth {
    private val PROTECTED_DIRS = setOf("databases", "backups", "shared_prefs")

    fun isProtectedPath(path: String): Boolean {
        val parts = path.lowercase().split('/', '\\')
        return parts.any { it in PROTECTED_DIRS }
    }

    fun detectMagicFormat(header: ByteArray): String? {
        if (header.size >= 4 && header[0] == 0x25.toByte() && header[1] == 0x50.toByte() && header[2] == 0x44.toByte() && header[3] == 0x46.toByte()) {
            return "pdf"
        }
        if (header.size >= 4 && header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() && header[3] == 0x47.toByte()) {
            return "png"
        }
        if (header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
            return "jpg"
        }
        if (header.size >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) {
            return "zip"
        }
        if (header.size >= 4 && header[0] == 0x7F.toByte() && header[1] == 0x45.toByte() && header[2] == 0x4C.toByte() && header[3] == 0x46.toByte()) {
            return "elf"
        }
        return null
    }

    private val ZIP_CONTAINER_EXTS = setOf("apk", "jar", "docx", "xlsx", "pptx", "odt", "ods", "odp", "epub")

    fun checkMagicMismatch(fileName: String, header: ByteArray): MagicMismatch? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        val detected = detectMagicFormat(header) ?: return null
        val normalizedExt = when {
            ext == "jpeg" -> "jpg"
            ext in ZIP_CONTAINER_EXTS -> "zip"
            else -> ext
        }
        return if (normalizedExt != detected) {
            MagicMismatch(fileName, ext, detected)
        } else null
    }

    /**
     * 2-stage duplicate finder: size bucket -> 64KB head+tail hash -> full SHA-256.
     */
    fun findDuplicates(files: List<File>): List<TwoStageDuplicateGroup> {
        val bySize = files.filter { file ->
            val isSym = runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
            !isSym && file.isFile && file.length() > 0L && !isProtectedPath(file.absolutePath)
        }
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            .groupBy { it.length() }
            .filterValues { it.size > 1 }

        val results = mutableListOf<TwoStageDuplicateGroup>()
        for ((size, group) in bySize) {
            val byPartial = group.mapNotNull { f -> runCatching { headTailHash(f) to f }.getOrNull() }
                .groupBy({ it.first }, { it.second })
                .filterValues { it.size > 1 }
            for ((_, candidates) in byPartial) {
                val byFull = candidates.mapNotNull { f -> runCatching { fullSha256(f) to f }.getOrNull() }
                    .groupBy({ it.first }, { it.second })
                    .filterValues { it.size > 1 }
                for ((hash, dupes) in byFull) {
                    results += TwoStageDuplicateGroup(hash, size, dupes.map { it.absolutePath })
                }
            }
        }
        return results
    }

    private fun headTailHash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val len = file.length()
        val chunk = 65536
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(minOf(chunk.toLong(), len).toInt())
            raf.readFully(head)
            digest.update(head)
            if (len > chunk) {
                val tailLen = minOf(chunk.toLong(), len - chunk).toInt()
                raf.seek(len - tailLen)
                val tail = ByteArray(tailLen)
                raf.readFully(tail)
                digest.update(tail)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fullSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { ins ->
            while (true) {
                val r = ins.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
