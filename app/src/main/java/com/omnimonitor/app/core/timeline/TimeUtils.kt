package com.omnimonitor.app.core.timeline

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.util.UUID

object TimeUtils {
    private val cachedBootId: String by lazy {
        try {
            File("/proc/sys/kernel/random/boot_id").readText().trim().ifBlank {
                "boot-${System.currentTimeMillis() - SystemClock.elapsedRealtime()}"
            }
        } catch (_: Exception) {
            UUID.nameUUIDFromBytes(
                "boot-${(System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60000L}".toByteArray()
            ).toString()
        }
    }

    fun bootId(context: Context? = null): String {
        val fromProc = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull()
        if (!fromProc.isNullOrBlank()) return fromProc
        if (context != null) {
            val bootCount = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1)
            if (bootCount >= 0) return "boot-cnt-$bootCount"
        }
        return cachedBootId
    }
    fun nowUtcMs(): Long = System.currentTimeMillis()
    fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}
