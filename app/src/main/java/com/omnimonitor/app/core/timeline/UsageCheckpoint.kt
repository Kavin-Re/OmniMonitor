package com.omnimonitor.app.core.timeline

import com.omnimonitor.app.core.datastore.DataPlanSettings
import kotlin.math.abs

/**
 * From where Android's events are read next. When the clock is changed by more than two seconds, Android moves all the
 * events it has stored by the same amount, so the checkpoint moves with them.
 */
internal data class UsageCheckpoint(val startUtc: Long, val movedByMs: Long = 0L) {
    /** The times under which the events that are read twice were stored before the clock was changed. */
    val oldStartUtc get() = startUtc - movedByMs - MovedEvents.TOLERANCE_MS
    val oldEndUtc get() = startUtc - movedByMs + OVERLAP_MS + MovedEvents.TOLERANCE_MS

    companion object {
        /** Android may deliver an event a little late. */
        const val OVERLAP_MS = 5_000L
        private const val DAY_MS = 24 * 60 * 60_000L

        fun of(settings: DataPlanSettings, nowUtc: Long, elapsedMs: Long, bootId: String): UsageCheckpoint {
            val saved = settings.usageIngestionCheckpointUtc
            if (saved <= 0L) return UsageCheckpoint(nowUtc - DAY_MS)
            val sameBoot = settings.usageCheckpointBootId == bootId && settings.usageCheckpointElapsedMs in 1..elapsedMs
            val moved = if (sameBoot) (nowUtc - elapsedMs) - (saved - settings.usageCheckpointElapsedMs) else 0L
            val movedBy = if (abs(moved) > MovedEvents.TOLERANCE_MS) moved else 0L
            val checkpoint = saved + movedBy
            // The clock was ahead before a restart, and by how much is not known. Everything since the start is new.
            val from = if (checkpoint > nowUtc) nowUtc - elapsedMs else checkpoint
            return UsageCheckpoint((from - OVERLAP_MS).coerceIn(nowUtc - 3 * DAY_MS, nowUtc), movedBy)
        }
    }
}

/** Events that are stored already, under the time of the old clock. Each one is found once. */
internal class MovedEvents(stored: List<Triple<Int, String?, Long>>) {
    private val left = stored.toMutableList()

    fun take(type: Int, packageName: String?, oldTimeUtc: Long): Boolean {
        val found = left.filter { it.first == type && it.second == packageName }
            .minByOrNull { abs(it.third - oldTimeUtc) }
            ?.takeIf { abs(it.third - oldTimeUtc) <= TOLERANCE_MS } ?: return false
        return left.remove(found)
    }

    companion object {
        /** Android ignores a smaller change of the clock, so its own amount can differ by as much. */
        const val TOLERANCE_MS = 2_000L
    }
}
