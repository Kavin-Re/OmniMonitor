package com.omnimonitor.app.feature.lockout

import android.content.Context
import com.omnimonitor.app.core.usage.UsageEventStream

/**
 * Remembers the limited page that is open. A game in full screen shows no address, so after a restart of OmniGuard or
 * of its accessibility service nothing on the screen tells that the page is still there.
 */
internal object OpenPageMemory {
    private const val PREFS = "omniguard_open_page"
    private const val SAVE_EVERY_MS = 15_000L

    /** False until it was looked up once since the start of the service or the process. */
    private var checked = false
    private var restored = false
    private var saved: UrlMatchObservation? = null
    private var savedAtElapsedMs = 0L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The limited page that is open now, also when it was seen last before a restart. */
    @Synchronized
    fun openPage(context: Context, nowElapsedMs: Long): UrlMatchObservation? {
        val page = UrlBarGamingWatcher.openPage(nowElapsedMs)
        if (page != null) {
            if (restored && !UrlBarGamingWatcher.isWorking(context)) {
                // Nobody would notice when this page is left.
                UrlBarGamingWatcher.dropRestoredPage(page)
                forgetChecks()
                return null
            }
            save(context, page, nowElapsedMs)
            return page
        }
        if (!checked && UrlBarGamingWatcher.isWorking(context)) {
            val found = if (UrlBarGamingWatcher.addressSeen) null else {
                val before = load(context, nowElapsedMs)
                // No answer from Android: asked again at the next tick.
                if (before == null) null else if (stayedInFront(context, before, nowElapsedMs) ?: return null) before else null
            }
            checked = true
            if (found != null) {
                restored = true
                return found.copy(observedAtUtc = WallClock.nowMs(), observedAtElapsedMs = nowElapsedMs)
                    .also { UrlBarGamingWatcher.restorePage(it) }
            }
            prefs(context).edit().clear().apply()
        } else if (checked && saved != null && UrlBarGamingWatcher.isRunning.value) {
            saved = null
            prefs(context).edit().clear().apply()
        }
        return null
    }

    /** The service ended. What it saw last may be true again when it comes back. */
    @Synchronized
    fun onServiceStopped() = forgetChecks()

    private fun forgetChecks() {
        checked = false
        restored = false
    }

    private fun save(context: Context, page: UrlMatchObservation, nowElapsedMs: Long) {
        val same = saved?.browserPackage == page.browserPackage && saved?.matchedDomain == page.matchedDomain
        if (same && nowElapsedMs - savedAtElapsedMs in 0 until SAVE_EVERY_MS) return
        saved = page
        savedAtElapsedMs = nowElapsedMs
        prefs(context).edit().putString("browser", page.browserPackage).putString("domain", page.matchedDomain)
            .putLong("seen_elapsed", nowElapsedMs).putInt("boot", SharedAppSessionManager.safeBootCount(context)).apply()
    }

    /** With the time when it was seen last. */
    private fun load(context: Context, nowElapsedMs: Long): UrlMatchObservation? {
        val prefs = prefs(context)
        val seen = prefs.getLong("seen_elapsed", -1L)
        if (prefs.getInt("boot", -1) != SharedAppSessionManager.safeBootCount(context) || seen !in 0..nowElapsedMs) return null
        return UrlMatchObservation(
            browserPackage = prefs.getString("browser", null) ?: return null,
            matchedDomain = prefs.getString("domain", null) ?: return null,
            observedAtUtc = 0L,
            observedAtElapsedMs = seen
        )
    }

    private fun stayedInFront(context: Context, page: UrlMatchObservation, nowElapsedMs: Long): Boolean? {
        val now = WallClock.nowMs()
        val seen = now - (nowElapsedMs - page.observedAtElapsedMs)
        val events = UsageEventStream.read(context, seen - ForegroundEventCursor.FIRST_LOOK_BACK_MS, now) ?: return null
        return UsageEventStream.sessions(events, seen, now + 1L)
            .any { it.packageName == page.browserPackage && it.startMs <= seen && it.endMs >= now }
    }

    internal fun resetForTest() {
        forgetChecks()
        saved = null
        savedAtElapsedMs = 0L
    }
}
