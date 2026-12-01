package today.siteblock.core

import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.StrengthenOnlyTarget

/**
 * The synced-command view of a GateController: only strengthen actions (add, resume, turn on, schedule a focus
 * window, re-anchor focus windows later). [monoClock] is the monotonic clock the gate uses. [isProtectedApp] is true
 * for packages installed as system apps, for home screen apps, keyboards and the default SMS and phone apps, and for
 * packages the phone can't see (see ProtectedAppCheck): nell may not block those (nor PackageId.remoteNeverBlock), so
 * it can never lock Jesse out of the gate or the phone. Nor may it block a site the sync needs (Domain.isRemotelyBlockable). Refused targets are acked
 * "ignored".
 */
class GateStrengthenTarget(
    private val gate: GateController,
    private val monoClock: () -> Long,
    private val isProtectedApp: (String) -> Boolean = { false },
) : StrengthenOnlyTarget {

    override fun remoteAddDomain(host: String): Boolean {
        if (Domain.normalize(host) != host || !Domain.isRemotelyBlockable(host)) return false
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

    /** Protected apps and sites are dropped from the window; with no target left it is refused. */
    override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean {
        val targets = spec.targets.filter {
            if (it.kind == BlockTarget.Kind.DOMAIN) Domain.isRemotelyBlockable(it.value) else mayBlock(it.value)
        }
        if (targets.isEmpty()) return false
        return gate.addFocusWindow(spec.copy(targets = targets), monoClock())
    }

    override fun remoteReanchorFocus(serverNowMs: Long): Boolean = gate.reanchorFocus(serverNowMs, monoClock())

    private fun mayBlock(packageId: String): Boolean =
        PackageId.normalize(packageId) == packageId && PackageId.isRemotelyBlockable(packageId) && !isProtectedApp(packageId)
}
