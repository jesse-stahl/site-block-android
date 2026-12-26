package today.siteblock.core

import today.siteblock.core.sync.CommandParser
import today.siteblock.core.sync.FocusWindowSpec

/** A weaken action waiting for the friction gate. */
sealed interface PendingWeaken {
    data object TurnOff : PendingWeaken
    data class Remove(val itemId: String) : PendingWeaken
    data class PauseFilter(val duration: PauseDuration) : PendingWeaken
    data class Whitelist(val packageId: String, val label: String) : PendingWeaken
    /** End a focus window from nell before its end. */
    data class EndFocus(val windowId: String) : PendingWeaken
}

/**
 * All of SiteBlock's action rules in one place (the Android port of the Mac AppModel's logic).
 * Strengthen = instant. Weaken = request -> wait -> confirm window -> PIN -> completePending.
 * Not thread-safe: confine to one thread (the app uses the main thread). [bootCount] identifies
 * the current boot so timed filter pauses and focus windows are judged per boot. Every list change is
 * passed to [onChange] for persistence. `now` is SystemClock.elapsedRealtime() ms; no rule here reads the wall clock.
 */
class GateController(
    initial: BlockList,
    private val bootCount: Int,
    private val onChange: (BlockList) -> Unit,
) {
    var list: BlockList = initial.normalized()
        private set

    var pending: PendingWeaken? = null
        private set

    private var machine = machineFor(list.settings)

    /** Monotonic time of the last focus checkpoint saved in this process; null = none yet (the first tick saves one). */
    private var lastFocusCheckpoint: Long? = null

    /**
     * Timers can change only while blocking is off, no focus window is listed (shortening the wait would cheapen
     * ending one early) and no weaken is mid-countdown.
     */
    val canChangeSettings: Boolean get() = !list.blockingOn && list.focusWindows.isEmpty() && pending == null

    // ---- strengthen: instant ----

    fun turnOn(): Boolean = commitIf(if (list.blockingOn) null else list.copy(blockingOn = true))

    fun addDomain(raw: String): Boolean = commitIf(list.withDomain(raw))

    fun addApp(packageId: String, label: String, source: ItemSource): Boolean =
        commitIf(list.withApp(packageId, label, source))

    fun addBuiltin(entry: CatalogEntry): Boolean = commitIf(list.withBuiltin(entry))

    fun resume(itemId: String): Boolean = commitIf(list.withPaused(itemId, false))

    fun resumeFilter(): Boolean = commitIf(if (list.filterPause == null) null else list.copy(filterPause = null))

    fun removeFromWhitelist(packageId: String): Boolean = commitIf(list.withoutWhitelisted(packageId))

    /**
     * Accept a focus window from nell. Strengthen: instant. True if it is (now) listed; false if it has no targets,
     * isn't 0-12 hours long, is already over by the server's time, starts more than 7 days ahead (see
     * FocusWindow.from), was ended early through the gate before (a replayed command), or the list is full.
     */
    fun addFocusWindow(spec: FocusWindowSpec, now: Long): Boolean {
        if (spec.id in list.endedFocusIds) return false
        if (list.focusWindows.any { it.id == spec.id }) return true
        val length = spec.endsAtMs - spec.startsAtMs
        if (spec.targets.isEmpty() || length <= 0 || length > CommandParser.MAX_FOCUS_MS) return false
        val window = FocusWindow.from(spec, now, bootCount) ?: return false
        return commitIf(list.withFocus(window))
    }

    // ---- allowed only while off (blocking off already paid the gate) ----

    fun pause(itemId: String): Boolean = commitIf(if (list.blockingOn) null else list.withPaused(itemId, true))

    fun setWaitMinutes(minutes: Int): Boolean =
        updateSettings(FrictionSettings.of(minutes, list.settings.confirmMinutes))

    fun setConfirmMinutes(minutes: Int): Boolean =
        updateSettings(FrictionSettings.of(list.settings.waitMinutes, minutes))

    // ---- weaken: gated ----

    fun requestTurnOff(now: Long): Boolean = begin(if (list.blockingOn) PendingWeaken.TurnOff else null, now)

    fun requestRemove(itemId: String, now: Long): Boolean =
        begin(if (list.item(itemId) != null) PendingWeaken.Remove(itemId) else null, now)

    fun requestPauseFilter(duration: PauseDuration, now: Long): Boolean =
        begin(if (enforcement(now).filterActive) PendingWeaken.PauseFilter(duration) else null, now)

    /** Gated even while blocking is off, like Remove: the hole would outlast turning blocking back on. */
    fun requestWhitelist(packageId: String, label: String, now: Long): Boolean {
        val added = list.withWhitelisted(packageId, label)?.whitelist?.last()
        return begin(added?.let { PendingWeaken.Whitelist(it.packageId, it.label) }, now)
    }

    /** Ending a focus window early is a weaken action: the same wait, confirm window and PIN. */
    fun requestEndFocus(windowId: String, now: Long): Boolean =
        begin(if (list.focusWindows.any { it.id == windowId }) PendingWeaken.EndFocus(windowId) else null, now)

    fun cancelPending() {
        pending = null
        machine.reset()
    }

    /**
     * Apply due transitions: drop a pending action whose window closed; clear an expired/stale filter pause; drop the
     * focus windows whose protected time is up (they end by themselves). While a window is listed its protected time
     * is checkpointed into the list at most once a minute (plus right away after a reboot and whenever one ends), so
     * the saved file isn't rewritten on every tick. See FocusWindow for what a hard power loss can lose.
     */
    fun tick(now: Long) {
        machine.tick(now)
        if (pending != null && machine.state == FrictionState.Idle) pending = null
        if (list.filterPause != null && !EnforcementPolicy.isFilterPaused(list, now, bootCount)) {
            commit(list.copy(filterPause = null))
        }
        if (list.focusWindows.isNotEmpty()) {
            val last = lastFocusCheckpoint
            val due = last == null || now < last || now - last >= CHECKPOINT_INTERVAL_MS
            val ended = list.focusWindows.any { it.isOver(now, bootCount) }
            val stale = list.focusWindows.any { it.bootCount != bootCount || it.checkpointMonotonic == null }
            if (due || ended || stale) checkpointFocus(now)
        }
    }

    /**
     * Saves every focus window's protected time now and drops the ones that are over. The app also calls this when
     * Android announces a shutdown or reboot, so a clean restart loses nothing but the time the phone is off.
     */
    fun checkpointFocus(now: Long) {
        if (list.focusWindows.isEmpty()) return
        val kept = list.focusWindows.map { it.checkpoint(now, bootCount) }.filterNot { it.isOver(now, bootCount) }
        commit(list.copy(focusWindows = kept))
        lastFocusCheckpoint = now
    }

    /**
     * After a sync: re-anchors every listed window against the server's time [serverNowMs] (FocusWindow.reanchored).
     * Strengthen only: a start can only move earlier (back to nell's start), a length only grow. True if anything changed.
     */
    fun reanchorFocus(serverNowMs: Long, now: Long): Boolean {
        val next = list.focusWindows.map { it.reanchored(serverNowMs, now, bootCount) }
        if (next == list.focusWindows) return false
        commit(list.copy(focusWindows = next))
        return true
    }

    fun canConfirm(now: Long): Boolean = pending != null && machine.canConfirm(now)

    fun remainingWait(now: Long): Long? = if (pending == null) null else machine.remainingWait(now)

    fun remainingConfirm(now: Long): Long? = if (pending == null) null else machine.remainingConfirm(now)

    /**
     * Call ONLY after the device-credential prompt succeeded. Applies [expected] if it is still the
     * pending action and the confirm window is still open at [now] (the prompt took time).
     */
    fun completePending(expected: PendingWeaken, now: Long): Boolean {
        if (pending != expected) return false
        if (!machine.confirm(now)) {
            if (machine.state == FrictionState.Idle) pending = null
            return false
        }
        pending = null
        machine.reset()
        when (expected) {
            PendingWeaken.TurnOff -> commit(list.copy(blockingOn = false, filterPause = null))
            is PendingWeaken.Remove -> list.without(expected.itemId)?.let { commit(it) }
            is PendingWeaken.PauseFilter -> commit(
                list.copy(filterPause = FilterPause(expected.duration.millis?.let { now + it }, bootCount)),
            )
            is PendingWeaken.Whitelist -> list.withWhitelisted(expected.packageId, expected.label)?.let { commit(it) }
            is PendingWeaken.EndFocus -> commit(list.withFocusEnded(expected.windowId))
        }
        return true
    }

    fun enforcement(now: Long): Enforcement = EnforcementPolicy.compute(list, now, bootCount)

    private fun begin(action: PendingWeaken?, now: Long): Boolean {
        if (action == null || pending != null) return false
        pending = action
        machine.reset()
        machine.request(now)
        return true
    }

    private fun updateSettings(next: FrictionSettings): Boolean {
        if (!canChangeSettings || next == list.settings) return false
        commit(list.copy(settings = next))
        machine = machineFor(next)
        return true
    }

    private fun commitIf(next: BlockList?): Boolean {
        if (next == null) return false
        commit(next)
        return true
    }

    private fun commit(next: BlockList) {
        list = next
        onChange(next)
    }

    private fun machineFor(s: FrictionSettings) = FrictionMachine(s.waitMillis, s.confirmMillis)

    companion object {
        /** While a focus window is listed, its protected time is saved at most this often (plus on changes). */
        const val CHECKPOINT_INTERVAL_MS = 60_000L
    }
}
