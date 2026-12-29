package com.omnimonitor.app.telemetry.forensics

data class DeepSleepSnapshot(
    val elapsedRealtimeMs: Long = 0L,
    val uptimeMs: Long = 0L,
    val deepSleepMs: Long = 0L,
    val deepSleepPercent: Float = 0f
)

data class ExitReasonEntry(
    val processName: String,
    val reason: String,
    val timestampMs: Long,
    val importance: Int,
    val pssKb: Long
)

data class ElfAlignmentReport(
    val apkPath: String,
    val totalNativeLibs: Int,
    val aligned16KbCount: Int,
    val unalignedLibs: List<String>
)
