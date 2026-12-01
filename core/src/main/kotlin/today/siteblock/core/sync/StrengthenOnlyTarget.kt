package today.siteblock.core.sync

/**
 * Everything a synced command may do on this phone. There is no remove, pause, turn-off or end-early method on purpose:
 * weakening stays behind the on-device wait, confirm window and PIN (GateController's weaken path).
 */
interface StrengthenOnlyTarget {
    /** Add (or resume, if paused) a canonical domain. True if it is on the list afterwards. */
    fun remoteAddDomain(host: String): Boolean
    /** Add (or resume, if paused) an app by package name. True if it is on the list afterwards. */
    fun remoteAddApp(packageId: String): Boolean
    /** Turn blocking on. True if blocking is on afterwards. */
    fun remoteTurnOn(): Boolean
    /** Accept a focus window that ends by itself. True if it is scheduled afterwards. */
    fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean
    /**
     * Re-anchor the listed focus windows against the server's time after a sync. It may only move a window's end
     * later (see FocusWindow.reanchored). True if anything changed. Does nothing unless the target supports it.
     */
    fun remoteReanchorFocus(serverNowMs: Long): Boolean = false
}

object RemoteApplier {
    /** Applies one parsed command through the strengthen-only target. Returns whether it is now in force. */
    fun apply(command: RemoteCommand, target: StrengthenOnlyTarget): Boolean = when (command) {
        is RemoteCommand.AddBlock ->
            if (command.target.kind == BlockTarget.Kind.DOMAIN) target.remoteAddDomain(command.target.value) else target.remoteAddApp(command.target.value)
        RemoteCommand.BlockingOn -> target.remoteTurnOn()
        is RemoteCommand.StartFocus -> target.remoteAddFocusWindow(command.spec)
    }
}
