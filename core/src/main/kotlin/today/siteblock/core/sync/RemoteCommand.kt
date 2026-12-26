package today.siteblock.core.sync

import kotlinx.serialization.Serializable
import today.siteblock.core.Domain
import today.siteblock.core.PackageId

/** What a synced block command can target. Mirrors nell's `BlockTarget` (src/shared/device-sync.ts). */
@Serializable
data class BlockTarget(val kind: Kind, val value: String) {
    @Serializable
    enum class Kind { DOMAIN, APP }
}

/**
 * A focus window as nell sent it, before this phone schedules it. Times are epoch ms on nell's clock; the phone's own
 * clock is never compared with them.
 */
data class FocusWindowSpec(
    val id: String,
    /** The focus template proposal Jesse confirmed once in Telegram. */
    val templateId: String,
    val targets: List<BlockTarget>,
    val startsAtMs: Long,
    val endsAtMs: Long,
    /** When nell created the command (used only when there is no server time). */
    val createdAtMs: Long = startsAtMs,
    /** The server's time when the command was fetched (runQuery readTime or the Date header); null if unknown. */
    val serverNowMs: Long? = null,
)

/**
 * The only three things nell can ask this phone to do. There is deliberately no case that removes, pauses, turns off
 * or ends anything: weakening stays behind the on-device wait, confirm window and PIN.
 */
sealed interface RemoteCommand {
    data class AddBlock(val target: BlockTarget) : RemoteCommand
    data object BlockingOn : RemoteCommand
    data class StartFocus(val spec: FocusWindowSpec) : RemoteCommand
}

sealed interface CommandDecision {
    data class Apply(val command: RemoteCommand) : CommandDecision
    /** Acknowledged as "ignored"; nothing changes on this phone. */
    data class Ignore(val reason: String) : CommandDecision
    /** For the Mac only: no ack, nothing changes. */
    data object NotForThisDevice : CommandDecision
    /** This phone acked it before (its sync state was lost): no ack, nothing changes, so it can't apply twice. */
    data object AlreadyAcked : CommandDecision
}

data class ParsedCommand(val id: String, val createdAt: Long, val decision: CommandDecision)

object CommandParser {
    const val DEVICE_ID = "android"
    const val MAX_FOCUS_MS = 12 * 3_600_000L
    /** A focus window may start at most 7 days ahead of the server's time (or, without one, of its createdAt). */
    const val MAX_FOCUS_LEAD_MS = 7 * 86_400_000L
    const val MAX_FOCUS_TARGETS = 200

    /**
     * Reads one block_commands document. Anything unknown, malformed, foreign or over-long is ignored, never applied.
     * [serverNowMs] is the server's time at the fetch (null if unknown): the only clock a focus window is checked against.
     */
    fun parse(id: String, fields: Map<String, FsValue>, serverNowMs: Long?): ParsedCommand {
        val createdAt = fields["createdAt"]?.asLong ?: 0L
        fun decided(decision: CommandDecision) = ParsedCommand(id, createdAt, decision)
        fun ignore(why: String) = decided(CommandDecision.Ignore(why))

        val devices = fields["devices"]?.asList.orEmpty().mapNotNull { it.asString }
        if (DEVICE_ID !in devices) return decided(CommandDecision.NotForThisDevice)
        if (fields["createdBy"]?.asString != "nell") return ignore("not created by nell")
        return when (fields["type"]?.asString) {
            "add_block" -> fields["target"]?.asMap?.let { target(it) }
                ?.let { decided(CommandDecision.Apply(RemoteCommand.AddBlock(it))) }
                ?: ignore("bad target")
            "blocking_on" -> decided(CommandDecision.Apply(RemoteCommand.BlockingOn))
            "focus_window" -> focus(id, createdAt, fields, serverNowMs)
            else -> ignore("unknown command type")
        }
    }

    private fun focus(id: String, createdAt: Long, fields: Map<String, FsValue>, serverNowMs: Long?): ParsedCommand {
        fun decided(decision: CommandDecision) = ParsedCommand(id, createdAt, decision)
        fun ignore(why: String) = decided(CommandDecision.Ignore(why))
        val start = fields["startsAt"]?.asLong ?: return ignore("bad times")
        val end = fields["endsAt"]?.asLong ?: return ignore("bad times")
        if (end <= start || end - start > MAX_FOCUS_MS) return ignore("a focus window must end after it starts and last at most 12 hours")
        // Over only by the server's clock, or (without one) if nell created it after its end. Never by the phone's clock.
        val created = createdAt.takeIf { it > 0 } ?: start
        if (end <= (serverNowMs ?: created)) return ignore("already over")
        if (start - (serverNowMs ?: created) > MAX_FOCUS_LEAD_MS) return ignore("starts more than 7 days ahead")
        val raw = fields["targets"]?.asList.orEmpty()
        if (raw.size > MAX_FOCUS_TARGETS) return ignore("too many targets")
        val targets = raw.mapNotNull { v -> v.asMap?.let { target(it) } }
        if (targets.isEmpty()) return ignore("no valid targets")
        val template = fields["approvedProposalId"]?.asString.orEmpty()
        if (template.isEmpty()) return ignore("no approved template")
        return decided(CommandDecision.Apply(RemoteCommand.StartFocus(FocusWindowSpec(id, template, targets, start, end, created, serverNowMs))))
    }

    /**
     * A target nell may set: a canonical domain the sync doesn't depend on (see Domain.isRemotelyBlockable), or a valid
     * package name that isn't a system package (see PackageId).
     */
    fun target(map: Map<String, FsValue>): BlockTarget? {
        val value = map["value"]?.asString ?: return null
        return when (map["kind"]?.asString) {
            "domain" -> if (Domain.normalize(value) == value && Domain.isRemotelyBlockable(value)) BlockTarget(BlockTarget.Kind.DOMAIN, value) else null
            "app" -> if (PackageId.normalize(value) == value && PackageId.isRemotelyBlockable(value)) BlockTarget(BlockTarget.Kind.APP, value) else null
            else -> null
        }
    }
}
