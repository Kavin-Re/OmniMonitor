package com.omnimonitor.app.feature.lockout

import android.app.usage.UsageEvents.Event
import android.content.Context
import com.omnimonitor.app.core.database.dao.LockDao
import com.omnimonitor.app.core.database.entity.LockGrantEntity
import com.omnimonitor.app.core.database.entity.LockRuleEntity
import com.omnimonitor.app.core.database.entity.LockTimerEntity
import com.omnimonitor.app.core.database.entity.LockUsageJournalEntity
import com.omnimonitor.app.core.usage.ForegroundSession
import com.omnimonitor.app.core.usage.UsageEventStream

/** Up to here all use is in the saved rows. It is saved together with them, so nothing is counted twice or never. */
data class CountedUntil(val wallMs: Long, val elapsedMs: Long, val bootCount: Int) {
    /** One row among the timers that is never active, which needs no change of the database. */
    fun toRow() = LockTimerEntity(
        timerKey = ROW_KEY, ruleId = "*", packageName = "*", userSerial = -1, timerType = "COUNTED_UNTIL",
        startedAtUtc = wallMs, expiresAtUtc = wallMs, lastActiveElapsedMs = elapsedMs, bootId = bootCount.toString(), active = false
    )

    companion object {
        const val ROW_KEY = "counted_until"

        fun of(row: LockTimerEntity) = CountedUntil(row.startedAtUtc, row.lastActiveElapsedMs, row.bootId.toIntOrNull() ?: -1)

        fun now(context: Context, nowElapsedMs: Long) =
            CountedUntil(WallClock.nowMs(), nowElapsedMs, SharedAppSessionManager.safeBootCount(context))
    }
}

/** A parent's time as it was saved, in the clock that started with [bootCount]. [target] is null for Parent Mode. */
internal data class SavedParentTime(val target: String?, val startElapsedMs: Long, val endElapsedMs: Long?, val bootCount: Int) {
    /** It is being ended now, if it was not over before. */
    fun endedNow(context: Context, nowElapsedMs: Long): SavedParentTime =
        if (bootCount != SharedAppSessionManager.safeBootCount(context)) this
        else copy(endElapsedMs = listOfNotNull(endElapsedMs, nowElapsedMs).min())
}

/**
 * Adds the use of limited apps while OmniGuard was not running. Android may end its process for minutes or hours, but it
 * keeps writing down which app is open. What the limits would not have counted stays out here too: passes, app-only time,
 * a parent's time, a parent's pause, study time and Night Quiet.
 *
 * Not known afterwards, and therefore not added: websites, music in the background, and calls.
 */
internal object UsageCatchUp {
    /** A longer time between two ticks was not watched. */
    const val GAP_MS = 60_000L
    private const val MAX_GAP_MS = 48 * 60 * 60_000L
    private const val RETRY_AFTER_MS = 15_000L
    private const val MINUTE_MS = 60_000L

    /** Events of one moment can be this far apart. */
    private const val SAME_MOMENT_MS = 2_000L

    private class Gap(val from: CountedUntil, val endElapsedMs: Long)

    private data class Piece(val app: String, val startMs: Long, val endMs: Long)

    private class Span(val startMs: Long, val endMs: Long)

    /** [untilNow]: it ends at this tick, so the tick has no time of its own to add. */
    class Found(val untilNow: Boolean, private val used: Map<String, List<LongRange>>) {
        val hasTime: Boolean get() = used.values.any { it.isNotEmpty() }

        /** The time in a row goes on through the gap, so a break is not put off by a restart. */
        fun continueSessions(
            states: Map<String, RuleRuntimeState>, rules: List<LockRuleEntity>, nowElapsedMs: Long, nowUtc: Long
        ): Map<String, RuleRuntimeState> = states + rules.mapNotNull { rule ->
            val before = states[rule.ruleId] ?: RuleRuntimeState()
            val after = used[rule.ruleId].orEmpty().filter { it.first > 0L }.fold(before) { state, part ->
                // Time that was counted at a later tick already.
                if (part.last <= state.lastActiveElapsedMs) return@fold state
                val lengthMs = part.last - part.first
                val startUtc = nowUtc - (nowElapsedMs - part.first)
                if (state.lastActiveElapsedMs == 0L || part.first - state.lastActiveElapsedMs > rule.gapForgivenessMs) {
                    RuleRuntimeState(lengthMs, part.last, startUtc)
                } else {
                    state.copy(sessionMs = state.sessionMs + lengthMs, lastActiveElapsedMs = part.last)
                }
            }
            if (after == before) null else rule.ruleId to after
        }
    }

    private var started = false
    private var waiting: Gap? = null
    private var triedAtElapsedMs = 0L

    /** Call once per tick, before its own time is added. Null when there was nothing to look up or Android did not answer. */
    suspend fun run(
        context: Context, dao: LockDao, rules: List<LockRuleEntity>, nowUtc: Long, nowElapsedMs: Long,
        webApps: WebAppHosts, guess: (List<String>, Long) -> String?
    ): Found? {
        val last = UsageAccumulator.countedUntil ?: if (started) null else dao.getTimer(CountedUntil.ROW_KEY)?.let(CountedUntil::of)
        if (last != null && (!started || nowElapsedMs - last.elapsedMs > GAP_MS)) {
            waiting = Gap(last, nowElapsedMs)
            triedAtElapsedMs = 0L
        }
        started = true
        val gap = waiting ?: return null
        if (triedAtElapsedMs > 0L && nowElapsedMs - triedAtElapsedMs in 0 until RETRY_AFTER_MS) return null
        triedAtElapsedMs = nowElapsedMs
        val untilNow = gap.endElapsedMs == nowElapsedMs
        val (deltas, used) = Lookup(context, dao, gap, nowUtc, nowElapsedMs).count(rules, webApps, guess) ?: return null
        // The new end is saved in the same step as the time. If that fails, the gap is still there at the next try.
        UsageAccumulator.saveCaughtUp(dao, deltas, if (untilNow) CountedUntil.now(context, nowElapsedMs) else null)
        waiting = null
        return Found(untilNow, used)
    }

    private class Lookup(
        private val context: Context, private val dao: LockDao, private val gap: Gap,
        private val nowUtc: Long, private val nowElapsedMs: Long
    ) {
        private val wallNowMs = WallClock.nowMs()
        private val bootCount = SharedAppSessionManager.safeBootCount(context)
        private val endMs = wallNowMs - (nowElapsedMs - gap.endElapsedMs)

        /** In the same start of the phone its uptime is right also when the clock was changed in between. */
        private val startMs = maxOf(wallOf(gap.from.elapsedMs, gap.from.bootCount) ?: gap.from.wallMs, endMs - MAX_GAP_MS)

        /** The limits use the trusted time, Android's events the clock on the screen. */
        private val toUtcMs = nowUtc - wallNowMs

        private fun wallOf(elapsedMs: Long, boot: Int): Long? = when (boot) {
            bootCount -> wallNowMs - (nowElapsedMs - elapsedMs)
            gap.from.bootCount -> gap.from.wallMs + (elapsedMs - gap.from.elapsedMs)
            else -> null
        }

        suspend fun count(
            rules: List<LockRuleEntity>, webApps: WebAppHosts, guess: (List<String>, Long) -> String?
        ): Pair<List<UsageDelta>, Map<String, List<LongRange>>>? {
            if (startMs >= endMs) return emptyList<UsageDelta>() to emptyMap()
            val events = UsageEventStream.read(context, startMs - ForegroundEventCursor.FIRST_LOOK_BACK_MS, endMs) ?: return null
            val sessions = UsageEventStream.sessions(webApps.attribute(events, guess), startMs, endMs).toList()
            if (sessions.isEmpty()) return emptyList<UsageDelta>() to emptyMap()
            val firstLockMs = events.firstOrNull { it.timestampMs >= startMs && it.eventType in ENDS_PARENT_TIME }?.timestampMs
            val parentTimes = listOfNotNull(
                SharedAppSessionManager.savedParentTime(context), ParentModeManager.savedParentTime(context)
            ).mapNotNull { time ->
                val from = wallOf(time.startElapsedMs, time.bootCount) ?: return@mapNotNull null
                val to = minOf(time.endElapsedMs?.let { wallOf(it, time.bootCount) } ?: endMs, firstLockMs ?: endMs)
                time.target to Span(from, to)
            }
            val timers = dao.getActiveTimers()
            val deltas = mutableListOf<UsageDelta>()
            val used = mutableMapOf<String, List<LongRange>>()
            for (rule in rules) {
                val pieces = piecesOf(rule, sessions, parentTimes, timers)
                deltas += deltasOf(rule, pieces.first, pieces.second)
                used[rule.ruleId] = pieces.first.map { elapsedOf(it.startMs)..elapsedOf(it.endMs) }
            }
            return deltas to used
        }

        private fun elapsedOf(wallMs: Long) = nowElapsedMs - (wallNowMs - wallMs)

        /** What counts for the limit, without overlaps, and what is only written down. */
        private suspend fun piecesOf(
            rule: LockRuleEntity, sessions: List<ForegroundSession>, parentTimes: List<Pair<String?, Span>>, timers: List<LockTimerEntity>
        ): Pair<List<Piece>, List<Piece>> {
            val members = GameLockoutCoordinator.limitedAppsOf(rule, dao.getMembersForRule(rule.ruleId), sessions.mapTo(mutableSetOf()) { it.packageName })
            // A limit that was turned on or changed meanwhile begins with that change.
            val fromMs = maxOf(startMs, rule.updatedAtUtc - toUtcMs)
            val shared = SharedAppSessionManager.isSharedModeActive(context)
            val appPasses = timers.filter { it.timerType == "APP_PASS" }
            val opened = sessions.filter { session ->
                session.packageName in members &&
                    // On a shared phone nobody was asked who opened it, so only what was being counted goes on.
                    !(shared && SharedAppSessionManager.isSharedTarget(session.packageName) && session.startMs > startMs + SAME_MOMENT_MS)
            }.flatMap { session ->
                val app = session.packageName
                val free = parentTimes.filter { (target, _) -> isParents(app, target) }.map { it.second } +
                    appPasses.filter { GameLockoutCoordinator.appPassKey(it.packageName) == GameLockoutCoordinator.appPassKey(app) }.map(::spanOf)
                Piece(app, maxOf(session.startMs, fromMs), session.endMs).without(free)
            }
            val outranked = timers.filter { it.ruleId == rule.ruleId && it.timerType in WHOLE_LIMIT_TIMERS }.map(::spanOf) +
                pausesByParent(rule)
            val (countOnly, counted) = opened.partition { GameLockoutCoordinator.isCountOnlyTarget(context, it.app) }
            fun rest(pieces: List<Piece>) = pieces.flatMap { it.without(outranked) }.flatMap(::withoutSchedules)
            return oneAtATime(rest(counted)) to rest(countOnly)
        }

        private fun isParents(app: String, target: String?): Boolean =
            if (target == null) SharedAppSessionManager.isSharedTarget(app) || UrlBarGamingWatcher.isBrowser(app)
            else SharedAppSessionManager.canonicalTargetKey(app) == SharedAppSessionManager.canonicalTargetKey(target)

        private fun spanOf(timer: LockTimerEntity) = Span(timer.startedAtUtc - toUtcMs, timer.expiresAtUtc - toUtcMs)

        private suspend fun pausesByParent(rule: LockRuleEntity): List<Span> =
            GrantsLedger.pausesSince(context, rule.ruleId, startMs + toUtcMs)
                .map { grant: LockGrantEntity -> Span(grant.startsAtUtc - toUtcMs, grant.expiresAtUtc - toUtcMs) }

        private fun Piece.without(spans: List<Span>): List<Piece> = spans.fold(listOf(this)) { rest, span ->
            rest.flatMap { listOf(it.copy(endMs = minOf(it.endMs, span.startMs)), it.copy(startMs = maxOf(it.startMs, span.endMs))) }
                .filter { it.endMs > it.startMs }
                .let { parts -> if (span.endMs <= span.startMs) rest else parts }
        }.filter { it.endMs > it.startMs }

        /** Night Quiet and study time change on whole minutes. */
        private fun withoutSchedules(piece: Piece): List<Piece> {
            val windows = listOf(GameLockoutCoordinator.sleepSchedule, GameLockoutCoordinator.studySchedule).filter { it.enabled }
            if (windows.isEmpty()) return listOf(piece)
            return piece.cutEvery { utc -> utc - Math.floorMod(utc, MINUTE_MS) + MINUTE_MS }
                .filterNot { part -> windows.any { ScheduleAndBurstEngine.isWithinSchedule(it, part.startMs + toUtcMs) } }
                .fold(mutableListOf()) { joined, part ->
                    val last = joined.lastOrNull()
                    if (last?.endMs == part.startMs) joined[joined.lastIndex] = last.copy(endMs = part.endMs) else joined += part
                    joined
                }
        }

        private fun Piece.cutEvery(nextUtc: (Long) -> Long): List<Piece> = buildList {
            var from = startMs
            while (from < endMs) {
                val to = minOf(endMs, nextUtc(from + toUtcMs) - toUtcMs)
                add(Piece(app, from, to))
                from = to
            }
        }

        /** Two limited apps side by side use up the time once. */
        private fun oneAtATime(pieces: List<Piece>): List<Piece> {
            var reached = Long.MIN_VALUE
            return pieces.sortedBy { it.startMs }.mapNotNull { piece ->
                val from = maxOf(piece.startMs, reached)
                reached = maxOf(reached, piece.endMs)
                piece.copy(startMs = from).takeIf { it.endMs > from }
            }
        }

        private suspend fun deltasOf(rule: LockRuleEntity, counted: List<Piece>, countOnly: List<Piece>): List<UsageDelta> {
            fun byDay(pieces: List<Piece>) = pieces
                .flatMap { piece -> piece.cutEvery { LockPolicyEngine.nextResetUtcMs(it, rule.zoneId, rule.resetHour) } }
                .groupBy { LockPolicyEngine.computeCycleKey(it.startMs + toUtcMs, rule.zoneId, rule.resetHour) }
            val days = byDay(counted)
            val watched = byDay(countOnly)
            val allowance = GrantsLedger.allowance(context, rule, nowUtc)
            return (days.keys + watched.keys).map { day ->
                val addedMs = days[day].orEmpty().sumOf { it.endMs - it.startMs }
                val usedMs = (UsageAccumulator.current(dao, rule.ruleId, day)?.usedMs ?: 0L) + addedMs
                UsageDelta(
                    rule.ruleId, day, addedMs, nowUtc,
                    graceBudgetMs = allowance.effectiveBudgetMs.takeIf {
                        addedMs > 0L && day == allowance.cycleKey && usedMs >= it + SessionEnforcementEngine.SAVE_GRACE_MS
                    },
                    journal = days[day].orEmpty().flatMap { journal(rule, day, it, "TICK") } +
                        watched[day].orEmpty().flatMap { journal(rule, day, it, "COUNT_ONLY") }
                )
            }
        }

        /** The usage view puts entries together that end shortly after each other, so a long time is written in minutes. */
        private fun journal(rule: LockRuleEntity, day: String, piece: Piece, source: String): List<LockUsageJournalEntity> {
            val user = ReinstallGuard.currentUserSerial(context)
            return piece.cutEvery { it + MINUTE_MS }.map { part ->
                LockUsageJournalEntity(
                    ruleId = rule.ruleId, cycleKey = day, packageName = piece.app, userSerial = user, bootId = "runtime",
                    startElapsedMs = elapsedOf(part.startMs).coerceAtLeast(0L), endElapsedMs = elapsedOf(part.endMs).coerceAtLeast(0L),
                    deltaMs = part.endMs - part.startMs, source = source, recordedAtUtc = part.endMs + toUtcMs
                )
            }
        }
    }

    private val WHOLE_LIMIT_TIMERS = setOf("PASS", "BREAK_GLASS", "STUDY_SPRINT")
    private val ENDS_PARENT_TIME = setOf(Event.SCREEN_NON_INTERACTIVE, Event.KEYGUARD_SHOWN, Event.DEVICE_SHUTDOWN, Event.DEVICE_STARTUP)

    internal fun resetForTest() {
        started = false
        waiting = null
        triedAtElapsedMs = 0L
    }
}
