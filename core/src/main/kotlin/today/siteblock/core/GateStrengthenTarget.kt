package today.siteblock.core

import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.StrengthenOnlyTarget

/**
 * The synced-command view of a GateController: only strengthen actions (add, resume, turn on, schedule a focus
 * window). [monoClock] is the monotonic clock the gate uses; [wallClock] is wall-clock ms.
 */
class GateStrengthenTarget(
    private val gate: GateController,
    private val monoClock: () -> Long,
    private val wallClock: () -> Long,
) : StrengthenOnlyTarget {

    override fun remoteAddDomain(host: String): Boolean {
        if (Domain.normalize(host) != host) return false
        val existing = gate.list.items.firstOrNull { host in it.domains }
        if (existing != null) {
            if (gate.list.isPaused(existing.id)) gate.resume(existing.id)
            return true
        }
        return gate.addDomain(host)
    }

    override fun remoteAddApp(packageId: String): Boolean {
        if (PackageId.normalize(packageId) != packageId || !PackageId.isBlockable(packageId)) return false
        val existing = gate.list.items.firstOrNull { packageId in it.packages }
        if (existing != null) {
            if (gate.list.isPaused(existing.id)) gate.resume(existing.id)
            return true
        }
        // The label is the package name: nell may block an app that isn't installed yet.
        return gate.addApp(packageId, packageId, ItemSource.MANUAL_APP)
    }

    override fun remoteTurnOn(): Boolean {
        gate.turnOn()
        return gate.list.blockingOn
    }

    override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean = gate.addFocusWindow(spec, monoClock(), wallClock())
}
