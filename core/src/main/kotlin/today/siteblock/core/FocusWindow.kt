package today.siteblock.core

import kotlinx.serialization.Serializable
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.CommandParser
import today.siteblock.core.sync.FocusWindowSpec

/**
 * A focus window from nell. It blocks its targets from [startsAtMs] until it is over, on top of the block list, and
 * then ends by itself. Ending it early is a weaken action (PendingWeaken.EndFocus). Like FilterPause, [untilMonotonic]
 * and [startsMonotonic] are monotonic times valid only while [bootCount] matches, so changing the clock (either way)
 * can't end or suspend a window early.
 */
@Serializable
data class FocusWindow(
    val id: String,
    val templateId: String,
    val targets: List<BlockTarget>,
    val startsAtMs: Long,
    val endsAtMs: Long,
    val untilMonotonic: Long,
    val bootCount: Int,
    /** Monotonic start in the same boot; null (older data) means the wall clock alone decides the start. */
    val startsMonotonic: Long? = null,
) {
    /** Over once the wall clock passed [endsAtMs] and, in the same known boot, the monotonic deadline too. */
    fun isOver(wallNow: Long, now: Long, currentBoot: Int): Boolean =
        wallNow >= endsAtMs && (!sameBoot(currentBoot) || now >= untilMonotonic)

    /**
     * Started once the wall clock reached [startsAtMs] or, in the same known boot, the monotonic start passed. Setting
     * the clock back therefore can't suspend a running window; setting it forward may only start one sooner.
     */
    fun hasStarted(wallNow: Long, now: Long, currentBoot: Int): Boolean {
        if (wallNow >= startsAtMs) return true
        val monoStart = startsMonotonic ?: return false
        return sameBoot(currentBoot) && now >= monoStart
    }

    fun isActive(wallNow: Long, now: Long, currentBoot: Int): Boolean =
        hasStarted(wallNow, now, currentBoot) && !isOver(wallNow, now, currentBoot)

    private fun sameBoot(currentBoot: Int): Boolean = bootCount != 0 && bootCount == currentBoot

    companion object {
        const val MAX_WINDOWS = 50
        /** "No wall clock given": windows are not considered (keeps old callers unchanged). */
        const val NO_WALL_CLOCK = Long.MIN_VALUE

        fun from(spec: FocusWindowSpec, wallNow: Long, now: Long, bootCount: Int) = FocusWindow(
            id = spec.id,
            templateId = spec.templateId,
            targets = spec.targets.take(CommandParser.MAX_FOCUS_TARGETS),
            startsAtMs = spec.startsAtMs,
            endsAtMs = spec.endsAtMs,
            untilMonotonic = now + (spec.endsAtMs - wallNow),
            bootCount = bootCount,
            startsMonotonic = now + (spec.startsAtMs - wallNow),
        )
    }
}
