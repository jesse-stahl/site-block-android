package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.BlockList
import today.siteblock.core.EnforcementPolicy
import today.siteblock.core.GateController
import today.siteblock.core.GateStrengthenTarget
import today.siteblock.core.ItemSource
import today.siteblock.core.PackageId

/** nell may never block a package that could lock Jesse out of the gate or the phone. */
class RemoteSystemAppTest {
    private val wall0 = 1_796_126_400_000L
    private val refused = listOf(
        "com.android.systemui", "com.android.settings", "com.google.android.gms", "com.google.android.gms.persistent",
        "com.google.android.gsf", "com.google.android.apps.nexuslauncher", "com.android.launcher3", "com.miui.home",
        "com.android.keyguard", PackageId.SELF,
    )

    private fun app(value: String) = FsValue.MapV(mapOf("kind" to FsValue.Str("app"), "value" to FsValue.Str(value)))

    private fun command(type: String, extra: Map<String, FsValue>) = mapOf(
        "type" to FsValue.Str(type), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
        "createdAt" to FsValue.Int64(wall0), "createdBy" to FsValue.Str("nell"),
    ) + extra

    @Test fun addBlockRefusesSystemPackages() {
        for (pkg in refused + "android") {
            val decision = CommandParser.parse("c1", command("add_block", mapOf("target" to app(pkg))), wall0).decision
            assertTrue(pkg, decision is CommandDecision.Ignore)
        }
    }

    @Test fun focusWindowsDropSystemTargets() {
        val fields = command(
            "focus_window",
            mapOf(
                "startsAt" to FsValue.Int64(wall0), "endsAt" to FsValue.Int64(wall0 + 3_600_000),
                "approvedProposalId" to FsValue.Str("p"),
                "targets" to FsValue.Arr(listOf(app("com.google.android.gms"), app("com.instagram.android"))),
            ),
        )
        val decision = CommandParser.parse("f1", fields, wall0).decision as CommandDecision.Apply
        val spec = (decision.command as RemoteCommand.StartFocus).spec
        assertEquals(listOf(BlockTarget(BlockTarget.Kind.APP, "com.instagram.android")), spec.targets)
        val onlySystem = fields + ("targets" to FsValue.Arr(listOf(app("com.google.android.gms"))))
        assertTrue(CommandParser.parse("f2", onlySystem, wall0).decision is CommandDecision.Ignore)
    }

    @Test fun theRemoteTargetRefusesSystemPackagesButLocalBlocksKeepTheirRules() {
        val g = GateController(BlockList(), 1) {}
        val remote = GateStrengthenTarget(g, monoClock = { 0L })
        for (pkg in refused) assertFalse(pkg, remote.remoteAddApp(pkg))
        assertTrue(g.list.items.isEmpty())
        // System and home screen apps the phone reports are refused too, also inside a focus window.
        val flagged = GateStrengthenTarget(g, monoClock = { 0L }, isProtectedApp = { it == "com.android.chrome" })
        assertFalse(flagged.remoteAddApp("com.android.chrome"))
        assertTrue(flagged.remoteAddApp("com.instagram.android"))
        val chrome = BlockTarget(BlockTarget.Kind.APP, "com.android.chrome")
        val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")
        assertFalse(flagged.remoteAddFocusWindow(FocusWindowSpec("f0", "p", listOf(chrome), wall0, wall0 + 3_600_000)))
        assertTrue(flagged.remoteAddFocusWindow(FocusWindowSpec("f1", "p", listOf(chrome, x), wall0, wall0 + 3_600_000)))
        assertEquals(listOf(x), g.list.focusWindows.single().targets)
        // Local blocks keep the existing neverBlock rules: Play services can still be blocked by hand.
        assertTrue(g.addApp("com.google.android.gms", "Play services", ItemSource.MANUAL_APP))
    }

    @Test fun aListedFocusWindowNeverEnforcesASystemPackage() {
        val spec = FocusWindowSpec("f1", "p", listOf(BlockTarget(BlockTarget.Kind.APP, "com.google.android.gms"), BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), wall0, wall0 + 3_600_000)
        // Written straight to the list, the way an older version could have stored it.
        val list = BlockList().withFocus(today.siteblock.core.FocusWindow.from(spec, 0, 1)!!)!!
        val e = EnforcementPolicy.compute(list, 0, 1)
        assertTrue(e.focusActive)
        assertTrue(e.appPackages.isEmpty())
    }
}
