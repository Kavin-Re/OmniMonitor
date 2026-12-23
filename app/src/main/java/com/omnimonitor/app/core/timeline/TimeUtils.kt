package com.omnimonitor.app.core.timeline

import android.os.SystemClock
import java.io.File
import java.util.UUID

object TimeUtils {
    private val cachedBootId: String by lazy {
        try {
            File("/proc/sys/kernel/random/boot_id").readText().trim().ifBlank {
                "boot-${System.currentTimeMillis() - SystemClock.elapsedRealtime()}"
            }
        } catch (_: Exception) {
            // Fallback bounded to current boot window
            UUID.nameUUIDFromBytes(
                "boot-${(System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60000L}".toByteArray()
            ).toString()
        }
    }

    fun bootId(): String = cachedBootId
    fun nowUtcMs(): Long = System.currentTimeMillis()
    fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}
