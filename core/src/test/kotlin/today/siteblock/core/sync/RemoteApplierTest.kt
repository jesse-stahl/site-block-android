package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteApplierTest {
    private class Recording : StrengthenOnlyTarget {
        val calls = mutableListOf<String>()
        override fun remoteAddDomain(host: String): Boolean { calls += "domain $host"; return true }
        override fun remoteAddApp(packageId: String): Boolean { calls += "app $packageId"; return false }
        override fun remoteTurnOn(): Boolean { calls += "on"; return true }
        override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean { calls += "focus ${spec.id}"; return true }
    }

    @Test fun eachCommandMapsToExactlyOneStrengthenAction() {
        val target = Recording()
        val spec = FocusWindowSpec("f1", "p1", listOf(BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), 0, 60_000)
        val results = listOf(
            RemoteApplier.apply(RemoteCommand.AddBlock(BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), target),
            RemoteApplier.apply(RemoteCommand.AddBlock(BlockTarget(BlockTarget.Kind.APP, "com.instagram.android")), target),
            RemoteApplier.apply(RemoteCommand.BlockingOn, target),
            RemoteApplier.apply(RemoteCommand.StartFocus(spec), target),
        )
        assertEquals(listOf(true, false, true, true), results)
        assertEquals(listOf("domain x.com", "app com.instagram.android", "on", "focus f1"), target.calls)
    }
}
