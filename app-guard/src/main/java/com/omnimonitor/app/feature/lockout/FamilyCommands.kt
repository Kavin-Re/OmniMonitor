package com.omnimonitor.app.feature.lockout

import android.content.Context

/** A child phone that reported to this one. [peerId] is its key in the outbox. */
data class KnownChild(val tag: String, val label: String, val understandsTarget: Boolean, val peerId: String)

sealed interface CommandPlan {
    /** [targets]: the outbox rows, one for each phone that has to confirm. */
    data class Send(val targetTag: String?, val targets: List<String>) : CommandPlan
    data class Refused(val reason: String) : CommandPlan
}

sealed interface SentCommand {
    data class Queued(val token: String) : SentCommand
    data class Refused(val reason: String) : SentCommand
}

/** The one way to give a paired phone a command. It decides who the command is for and in which version it is sent. */
object FamilyCommands {
    const val UPDATE_FIRST = "Update this phone to send to it alone."

    fun children(context: Context): List<KnownChild> = ChildReports.all(context)
        .map {
            KnownChild(it.tag, it.label, it.understandsTarget, ChildPhone(ParentCommandEngine.getPairId(context), it.tag).peerId)
        }.sortedBy { it.label }

    /**
     * [tag] null means every child. An app from before the targets applies whatever it gets, so a command for one of
     * several phones is never sent in the old form.
     */
    fun plan(pairId: String, children: List<KnownChild>, tag: String?): CommandPlan {
        val chosen = if (tag == null) children else children.filter { it.tag == tag }
        if (children.isEmpty()) return CommandPlan.Send(null, listOf(pairId))
        if (tag == null) {
            val (current, older) = chosen.partition { it.understandsTarget }
            val rows = current.map { it.peerId } + if (older.isEmpty()) emptyList() else listOf(pairId)
            return CommandPlan.Send(if (older.isEmpty()) SignedParentCommand.ALL_PHONES else null, rows)
        }
        val child = chosen.firstOrNull() ?: return CommandPlan.Refused("This phone has not reported yet. Sync with it first.")
        return when {
            child.understandsTarget -> CommandPlan.Send(child.tag, listOf(child.peerId))
            children.size == 1 -> CommandPlan.Send(null, listOf(pairId))
            else -> CommandPlan.Refused(UPDATE_FIRST)
        }
    }

    /** Who gets the answer to a request signed with [tag]. An older app sends none, and then any phone may be meant. */
    fun targetFor(context: Context, tag: String): String? = children(context).let { all ->
        if (tag.isEmpty() && all.size < 2) null else tag
    }

    /** Signs and queues one command. Call only after the owner's credential check. */
    suspend fun enqueue(context: Context, type: ParentCommandType, minutes: Int, tag: String?, ttlMs: Long? = null): SentCommand =
        prepare(context, type, minutes, tag, ttlMs) { token, targets -> FamilyOutbox.enqueue(context, token, targets = targets) }

    /** As [enqueue], for buttons: also starts a sync at once. */
    fun send(context: Context, type: ParentCommandType, minutes: Int, tag: String?, ttlMs: Long? = null): SentCommand =
        prepare(context, type, minutes, tag, ttlMs) { token, targets -> FamilyOutbox.send(context, token, targets) }

    private inline fun prepare(
        context: Context, type: ParentCommandType, minutes: Int, tag: String?, ttlMs: Long?, deliver: (String, List<String>) -> Unit
    ): SentCommand {
        val secret = ParentCommandEngine.getPairedSecretBase32(context)?.let(TotpEngine::decodeBase32)?.takeIf { it.isNotEmpty() }
            ?: return SentCommand.Refused("Pair with the other phone first.")
        val plan = when (val p = plan(ParentCommandEngine.getPairId(context), children(context), tag)) {
            is CommandPlan.Refused -> return SentCommand.Refused(p.reason)
            is CommandPlan.Send -> p
        }
        val ruleId = GameLockoutCoordinator.DEFAULT_GAMES_POOL_ID
        val sequence = ParentCommandEngine.nextParentSequence(context)
        val now = TrustedTimeClock.now(context = context).trustedUtcMs
        val command = if (ttlMs == null) {
            ParentCommandEngine.signCommand(secret, type, ruleId, minutes, sequence, now, targetTag = plan.targetTag)
        } else {
            ParentCommandEngine.signCommand(secret, type, ruleId, minutes, sequence, now, ttlMs, plan.targetTag)
        }
        val token = command.toTokenString()
        deliver(token, plan.targets)
        return SentCommand.Queued(token)
    }
}
