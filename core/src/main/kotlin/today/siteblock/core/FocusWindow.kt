package today.siteblock.core

import kotlinx.serialization.Serializable
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.CommandParser
import today.siteblock.core.sync.FocusWindowSpec

/**
 * A focus window from nell. It blocks its targets on top of the block list and then ends by itself. Ending it early is
 * a weaken action (PendingWeaken.EndFocus).
 *
 * The wall clock never decides anything here. Each window counts its own protected time: SystemClock.elapsedRealtime()
 * (deep sleep included) within one boot, checkpointed into the block list on every tick. After a reboot it resumes
 * from the last checkpoint and the downtime isn't counted. It starts once [startDelayMs] of protected time has passed
 * and is over only after a further [durationMs] (never more than 12 hours), or when it is ended through the gate.
 * Changing the clock, with or without a reboot, therefore can't end, pause or shorten a window.
 */
@Serializable
data class FocusWindow(
    val id: String,
    val templateId: String,
    val targets: List<BlockTarget>,
    /** As nell sent them (nell's clock). Shown to Jesse; never used to decide whether the window is on. */
    val startsAtMs: Long,
    val endsAtMs: Long,
    /** Protected time to wait, after it arrived, before it starts. */
    val startDelayMs: Long = 0,
    /** Protected time it blocks once started; capped at [MAX_DURATION_MS] whatever is stored. */
    val durationMs: Long = endsAtMs - startsAtMs,
    /** Protected time since it arrived, as of the last checkpoint. */
    val elapsedMs: Long = 0,
    /** SystemClock.elapsedRealtime() at the last checkpoint, valid only in [bootCount]; null = none yet. */
    val checkpointMonotonic: Long? = null,
    val bootCount: Int = 0,
) {
    private val startAt: Long get() = startDelayMs.coerceAtLeast(0)
    private val endAt: Long get() = startAt + durationMs.coerceIn(0, MAX_DURATION_MS)

    /** Protected time since it arrived. Only time within the checkpoint's boot counts; a new boot adds nothing. */
    fun elapsedAt(now: Long, currentBoot: Int): Long {
        val base = elapsedMs.coerceAtLeast(0)
        val at = checkpointMonotonic ?: return base
        return if (bootCount != currentBoot || now < at) base else base + (now - at)
    }

    fun hasStarted(now: Long, currentBoot: Int): Boolean = elapsedAt(now, currentBoot) >= startAt

    fun isOver(now: Long, currentBoot: Int): Boolean = elapsedAt(now, currentBoot) >= endAt

    fun isActive(now: Long, currentBoot: Int): Boolean = hasStarted(now, currentBoot) && !isOver(now, currentBoot)

    /** Protected time until it starts (not started yet) or until it ends (on now). */
    fun remainingMs(now: Long, currentBoot: Int): Long {
        val elapsed = elapsedAt(now, currentBoot)
        return (if (elapsed < startAt) startAt - elapsed else endAt - elapsed).coerceAtLeast(0)
    }

    /** Folds the protected time so far into [elapsedMs] and restarts counting from [now] in [currentBoot]. */
    fun checkpoint(now: Long, currentBoot: Int): FocusWindow =
        copy(elapsedMs = elapsedAt(now, currentBoot), checkpointMonotonic = now, bootCount = currentBoot)

    companion object {
        const val MAX_WINDOWS = 50
        const val MAX_DURATION_MS = CommandParser.MAX_FOCUS_MS

        /**
         * Schedules [spec] at monotonic [now]. The phone's wall clock isn't used: with the server's time the window
         * waits until startsAt and runs to endsAt; without it, it starts once the lead time nell gave it (startsAt minus
         * createdAt) has passed and runs the full remaining length (endsAt minus max(startsAt, createdAt)). Delivery
         * delay can only make it later, never shorter. Null if no time is left.
         */
        fun from(spec: FocusWindowSpec, now: Long, bootCount: Int): FocusWindow? {
            val reference = spec.serverNowMs ?: spec.createdAtMs
            val delay = (spec.startsAtMs - reference).coerceAtLeast(0)
            val runFor = spec.endsAtMs - maxOf(spec.startsAtMs, reference)
            if (runFor <= 0) return null
            return FocusWindow(
                id = spec.id,
                templateId = spec.templateId,
                targets = spec.targets.take(CommandParser.MAX_FOCUS_TARGETS),
                startsAtMs = spec.startsAtMs,
                endsAtMs = spec.endsAtMs,
                startDelayMs = delay,
                durationMs = minOf(runFor, MAX_DURATION_MS),
                elapsedMs = 0,
                checkpointMonotonic = now,
                bootCount = bootCount,
            )
        }
    }
}
