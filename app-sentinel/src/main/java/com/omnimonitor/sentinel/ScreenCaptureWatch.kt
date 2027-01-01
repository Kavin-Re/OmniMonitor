package com.omnimonitor.sentinel

/** Turns repeated looks at who captures the screen into one start and one end for each capture. */
internal class ScreenCaptureWatch {
    sealed interface Change {
        data class Started(val packageName: String) : Change
        data class Ended(val packageName: String, val durationMs: Long) : Change
    }

    private var current: Pair<String, Long>? = null

    /** When Shizuku is gone ([readable] is false) nobody knows, so a running capture neither ends nor starts anew. */
    @Synchronized
    fun update(packageName: String?, readable: Boolean, nowMs: Long): List<Change> {
        val before = current
        if (!readable || packageName == before?.first) return emptyList()
        current = packageName?.let { it to nowMs }
        return listOfNotNull(
            before?.let { (pkg, sinceMs) -> Change.Ended(pkg, (nowMs - sinceMs).coerceAtLeast(0L)) },
            packageName?.let { Change.Started(it) }
        )
    }

    @Synchronized
    fun clear() {
        current = null
    }
}
