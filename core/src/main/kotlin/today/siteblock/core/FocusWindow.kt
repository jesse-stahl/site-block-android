package today.siteblock.core

import kotlinx.serialization.Serializable
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.CommandParser
import today.siteblock.core.sync.FocusWindowSpec

/**
 * A focus window from nell. It blocks its targets on top of the block list and then ends by itself. Ending it early is
 * a weaken action (PendingWeaken.EndFocus).
 *
 * The phone's wall clock never decides anything here. Each window counts its own protected time:
 * SystemClock.elapsedRealtime() (deep sleep included) within one boot. Within a boot the stored checkpoint is exact
 * (elapsed time = [elapsedMs] + now - [checkpointMonotonic]); only a reboot needs a fresh one, so the gate saves a
 * checkpoint at most once a minute, on every change and when Android announces a shutdown. After a reboot the window
 * resumes from the last saved checkpoint. Not counted: the time the phone is off, and, after a hard power loss (battery
 * pulled or dead, a crash reboot, no shutdown broadcast), the time since the last checkpoint: up to a minute while
 * awake, or the whole span of a deep sleep, since nothing ticks while the phone sleeps. Either way the window runs
 * that much later, never shorter.
 *
 * It starts once [startDelayMs] of protected time has passed and is over only after a further [durationMs] (never
 * more than 12 hours), or when it is ended through the gate. Each sync re-anchors it against the server's time
 * ([reanchored]): a start the phone's off time pushed past nell's start comes back to it, the length never shrinks and
 * the end is never before nell's end. Changing the clock, with or without a reboot, therefore can't
 * end, pause or shorten a window.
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

    /**
     * Re-anchors against the server's time [serverNowMs] (at monotonic [now]). Strengthen only:
     * - Start: never later, and earlier if the time the phone was off (not counted) has pushed it past nell's start:
     *   startDelay = min(startDelay, elapsed + max(0, [startsAtMs] - serverNow)). Once started it doesn't move.
     * - Length: never shorter. If nell's end ([endsAtMs]) is further away than this window's own end, it grows to
     *   reach it, capped at [MAX_DURATION_MS] in all. So it always runs its full length and never ends before nell's end.
     * Never revives a window that is over. Returns this if nothing changes.
     */
    fun reanchored(serverNowMs: Long, now: Long, currentBoot: Int): FocusWindow {
        if (isOver(now, currentBoot)) return this
        val elapsed = elapsedAt(now, currentBoot)
        val start = minOf(startAt, elapsed + (startsAtMs - serverNowMs).coerceAtLeast(0))
        val length = durationMs.coerceIn(0, MAX_DURATION_MS)
        val serverRemaining = endsAtMs - serverNowMs
        val wanted = if (serverRemaining > 0) (elapsed + serverRemaining - start).coerceAtMost(MAX_DURATION_MS) else 0
        if (start >= startAt && wanted <= length) return this
        return copy(startDelayMs = start, durationMs = if (wanted > length) wanted else durationMs)
    }

    /** Folds the protected time so far into [elapsedMs] and restarts counting from [now] in [currentBoot]. */
    fun checkpoint(now: Long, currentBoot: Int): FocusWindow =
        copy(elapsedMs = elapsedAt(now, currentBoot), checkpointMonotonic = now, bootCount = currentBoot)

    companion object {
        const val MAX_WINDOWS = 50
        /** How many ids of windows ended early through the gate are remembered (so a replay can't add one back). */
        const val MAX_ENDED_IDS = 200
        const val MAX_DURATION_MS = CommandParser.MAX_FOCUS_MS
        /** A window may start at most this far ahead (by the server's time); farther ones are refused. */
        const val MAX_LEAD_MS = CommandParser.MAX_FOCUS_LEAD_MS

        /**
         * Schedules [spec] at monotonic [now]. The phone's wall clock isn't used: with the server's time the window
         * waits until startsAt and runs to endsAt; without it, it starts once the lead time nell gave it (startsAt minus
         * createdAt) has passed and runs the full remaining length (endsAt minus max(startsAt, createdAt)). Delivery
         * delay can only make it later, never shorter. Null if no time is left or it starts more than [MAX_LEAD_MS] ahead.
         */
        fun from(spec: FocusWindowSpec, now: Long, bootCount: Int): FocusWindow? {
            val reference = spec.serverNowMs ?: spec.createdAtMs
            val delay = (spec.startsAtMs - reference).coerceAtLeast(0)
            if (delay > MAX_LEAD_MS) return null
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
