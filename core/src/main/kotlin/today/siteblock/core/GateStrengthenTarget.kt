package today.siteblock.core

import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.StrengthenOnlyTarget

/**
 * The synced-command view of a GateController: only strengthen actions (add, resume, turn on, schedule a focus
 * window). [monoClock] is the monotonic clock the gate uses. [isProtectedApp] is true for packages installed as system
 * apps and for home screen apps: nell may not block those (nor PackageId.remoteNeverBlock), so it can never lock Jesse
 * out of the gate or the phone. Refused targets are acked "ignored".
 */
class GateStrengthenTarget(
    private val gate: GateController,
    private val monoClock: () -> Long,
    private val isProtectedApp: (String) -> Boolean = { false },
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
        if (!mayBlock(packageId)) return false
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

    /** System and home screen apps are dropped from the window; with no target left it is refused. */
    override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean {
        val targets = spec.targets.filter { it.kind == BlockTarget.Kind.DOMAIN || mayBlock(it.value) }
        if (targets.isEmpty()) return false
        return gate.addFocusWindow(spec.copy(targets = targets), monoClock())
    }

    private fun mayBlock(packageId: String): Boolean =
        PackageId.normalize(packageId) == packageId && PackageId.isRemotelyBlockable(packageId) && !isProtectedApp(packageId)
}
