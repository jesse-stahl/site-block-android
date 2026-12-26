package today.siteblock.core

import today.siteblock.core.sync.BlockTarget

/** What the services must enforce right now. Computed from the BlockList; never persisted. */
data class Enforcement(
    /** The user's master switch. A focus window can enforce while this is off (see [enforcing]). */
    val blockingOn: Boolean,
    val appPackages: Set<String>,
    /** Domains the DNS filter blocks (user sites + focus sites + DoH providers); empty when the filter is off. */
    val filterDomains: List<String>,
    val filterActive: Boolean,
    val filterPaused: Boolean,
    /** Whitelisted apps the VPN must leave out; empty when the filter is off. */
    val vpnExemptPackages: Set<String> = emptySet(),
    /** A focus window from nell is blocking right now. */
    val focusActive: Boolean = false,
    /** A focus window from nell is listed and not over: blocking now or still to come. */
    val focusListed: Boolean = focusActive,
) {
    /** Something is enforced: the block list, a focus window, or both. */
    val enforcing: Boolean get() = blockingOn || focusActive

    /**
     * The settings guard runs whenever anything is enforced, and also while a focus window is only scheduled, so
     * SiteBlock can't be uninstalled or unhooked (accessibility, device admin) before the window starts.
     */
    val guardActive: Boolean get() = blockingOn || focusActive || focusListed

    /** VPN / Private DNS screens are guarded only while the web filter is actually running. */
    val guardNetworkSettings: Boolean get() = filterActive

    companion object {
        val OFF = Enforcement(false, emptySet(), emptyList(), filterActive = false, filterPaused = false)
    }
}

object EnforcementPolicy {

    fun isFilterPaused(list: BlockList, now: Long, bootCount: Int): Boolean {
        val pause = list.filterPause ?: return false
        val until = pause.untilMonotonic ?: return true
        return pause.bootCount == bootCount && now < until
    }

    /** Focus windows blocking right now (judged by protected elapsed time only, never the wall clock). */
    fun activeFocus(list: BlockList, now: Long, bootCount: Int): List<FocusWindow> =
        list.focusWindows.filter { it.isActive(now, bootCount) }

    /**
     * [now] is SystemClock.elapsedRealtime() ms; [bootCount] identifies the current boot. Enforces the active list
     * items when blocking is on, plus every active focus window's targets. The filter runs only if it isn't paused and
     * at least one site is blocked. A paused filter stays paused during a window.
     */
    fun compute(list: BlockList, now: Long, bootCount: Int): Enforcement {
        val focus = activeFocus(list, now, bootCount)
        val listed = list.focusWindows.any { !it.isOver(now, bootCount) }
        if (!list.blockingOn && focus.isEmpty()) return if (listed) Enforcement.OFF.copy(focusListed = true) else Enforcement.OFF
        val active = if (list.blockingOn) list.activeItems() else emptyList()
        val focusTargets = focus.flatMap { it.targets }
        val focusDomains = focusTargets.filter { it.kind == BlockTarget.Kind.DOMAIN }.map { it.value }.filter { Domain.isRemotelyBlockable(it) }
        val focusApps = focusTargets.filter { it.kind == BlockTarget.Kind.APP }.map { it.value }.filter { PackageId.isRemotelyBlockable(it) }
        val userDomains = (active.flatMap { it.domains } + focusDomains).distinct()
        val paused = isFilterPaused(list, now, bootCount)
        val filterActive = !paused && userDomains.isNotEmpty()
        return Enforcement(
            blockingOn = list.blockingOn,
            appPackages = (active.flatMap { it.packages } + focusApps).toSet(),
            filterDomains = if (filterActive) (userDomains + DohProviders.hostnames).distinct() else emptyList(),
            filterActive = filterActive,
            filterPaused = paused,
            vpnExemptPackages = if (filterActive) list.whitelist.map { it.packageId }.toSet() else emptySet(),
            focusActive = focus.isNotEmpty(),
            focusListed = listed,
        )
    }
}
