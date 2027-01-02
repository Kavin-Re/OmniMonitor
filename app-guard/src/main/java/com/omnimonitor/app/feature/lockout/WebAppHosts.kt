package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents.Event
import android.content.SharedPreferences
import com.omnimonitor.app.core.usage.UsageTransition
import java.util.TreeMap

/**
 * A web app only starts in its own package. The page then runs in an activity of the browser, in the same task and
 * without an address bar, and Android names only the browser. This finds out which web app such a page belongs to.
 *
 * A page that opens right after the start of a web app is that web app. One that comes back from the recent apps has no
 * start, so the web app has to be guessed. [saved] keeps the last starts, because the guard may itself be restarted.
 */
internal class WebAppHosts(private val saved: SharedPreferences? = null) {
    private class Page(val webApp: String?, var pausedAtMs: Long? = null)

    private val startedAt = TreeMap<Long, String>()

    /** The same events are read more than once and must get the same answer each time. */
    private val answers = object : LinkedHashMap<UsageTransition, String?>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UsageTransition, String?>) = size > KEEP_ANSWERS
    }
    private val pages = mutableListOf<Page>()
    private var lastPage: Page? = null
    private var lastPageEventMs = 0L
    private var lastPageOpenedMs = 0L
    private var otherAppOpenedMs = 0L

    init {
        saved?.getString(KEY_STARTS, null)?.lines()?.forEach { line ->
            line.substringBefore(' ').toLongOrNull()?.let { startedAt[it] = line.substringAfter(' ') }
        }
    }

    /** [guess] gets the web apps that were started before, the last one first, and the time when the page was opened. */
    fun attribute(
        events: List<UsageTransition>,
        guess: (startedBefore: List<String>, openedAtMs: Long) -> String? = { before, _ -> before.firstOrNull() }
    ): List<UsageTransition> {
        // Android moves its events when the clock is changed. Then everything is looked at again.
        if (events.any { isPage(it) && it !in answers && it.timestampMs < lastPageEventMs - LATE_EVENT_MS }) forgetPages()
        return events.map { event ->
            when {
                isPage(event) -> {
                    val webApp = if (event in answers) answers[event] else ownerOf(event, guess).also { answers[event] = it }
                    if (webApp == null) event else event.copy(packageName = webApp)
                }
                event.eventType == Event.ACTIVITY_RESUMED -> event.also(::onOtherPage)
                else -> event
            }
        }
    }

    private fun isPage(event: UsageTransition) = HOST in event.className && !GameClassifier.isWebApp(event.packageName)

    private fun onOtherPage(event: UsageTransition) {
        if (GameClassifier.isWebApp(event.packageName)) remember(event)
        // Dialogs on top of the page do not change what is under them.
        else if (SharedAppSessionManager.isTransientSystemOrIme(event.packageName, "") || "permissioncontroller" in event.packageName) return
        otherAppOpenedMs = maxOf(otherAppOpenedMs, event.timestampMs)
    }

    private fun ownerOf(event: UsageTransition, guess: (List<String>, Long) -> String?): String? {
        val at = event.timestampMs
        val page = when (event.eventType) {
            Event.ACTIVITY_RESUMED -> opened(at, guess).also {
                pages -= it
                pages += it
                it.pausedAtMs = null
                lastPageOpenedMs = at
            }
            Event.ACTIVITY_STOPPED -> (pages.filter { it.pausedAtMs != null }.minByOrNull { it.pausedAtMs!! } ?: current(at, guess))
                .also { pages -= it }
            else -> current(at, guess).also { if (event.eventType == Event.ACTIVITY_PAUSED) it.pausedAtMs = at }
        }
        if (event.eventType != Event.ACTIVITY_STOPPED) lastPage = page
        lastPageEventMs = maxOf(lastPageEventMs, at)
        return page.webApp
    }

    private fun current(atMs: Long, guess: (List<String>, Long) -> String?): Page =
        lastPage ?: Page(guess(startedBefore(atMs), atMs)).also { pages += it }

    private fun opened(atMs: Long, guess: (List<String>, Long) -> String?): Page {
        val start = startedAt.floorEntry(atMs)
        // Each start opens one page.
        if (start != null && atMs - start.key <= OPENS_WITHIN_MS && start.key > lastPageOpenedMs) return Page(start.value)
        val before = lastPage
        if (before != null && otherAppOpenedMs !in lastPageEventMs..atMs) return before
        val webApp = guess(startedBefore(atMs), atMs)
        return pages.lastOrNull { it.webApp == webApp && it.pausedAtMs == null } ?: Page(webApp)
    }

    private fun startedBefore(atMs: Long): List<String> =
        startedAt.headMap(atMs, true).ifEmpty { startedAt }.values.reversed().distinct()

    private fun remember(event: UsageTransition) {
        if (startedAt.put(event.timestampMs, event.packageName) == event.packageName) return
        while (startedAt.size > KEEP_STARTS) startedAt.pollFirstEntry()
        saved?.edit()?.putString(KEY_STARTS, startedAt.entries.joinToString("\n") { "${it.key} ${it.value}" })?.apply()
    }

    private fun forgetPages() {
        answers.clear()
        pages.clear()
        lastPage = null
        lastPageEventMs = 0L
        lastPageOpenedMs = 0L
        otherAppOpenedMs = 0L
    }

    companion object {
        const val PREFS = "omniguard_web_apps"
        private const val KEY_STARTS = "starts"

        /** org.chromium.chrome.browser.webapps.SameTaskWebApkActivity, also in browsers built from Chromium. */
        private const val HOST = "WebApkActivity"

        /** The browser may have to start first. */
        private const val OPENS_WITHIN_MS = 20_000L
        private const val LATE_EVENT_MS = 2_000L
        private const val KEEP_STARTS = 50
        private const val KEEP_ANSWERS = 2_000

        /** The title of the window, then the limited web app that was started last, so that Recents is no way around a limit. */
        fun guess(
            startedBefore: List<String>, limited: Set<String>, titles: Collection<String>, labelOf: (String) -> String
        ): String? {
            val byTitle = (startedBefore + limited).distinct().filter { app ->
                val label = labelOf(app).trim()
                label.isNotEmpty() && titles.any { it.trim().equals(label, ignoreCase = true) }
            }
            return byTitle.singleOrNull() ?: startedBefore.firstOrNull { it in limited } ?: limited.singleOrNull() ?: startedBefore.firstOrNull()
        }
    }
}
