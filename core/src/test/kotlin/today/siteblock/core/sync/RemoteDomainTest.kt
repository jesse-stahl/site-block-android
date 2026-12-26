package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.BlockList
import today.siteblock.core.Domain
import today.siteblock.core.EnforcementPolicy
import today.siteblock.core.FocusWindow
import today.siteblock.core.GateController
import today.siteblock.core.GateStrengthenTarget

/** nell may never block a site the sync itself (or the phone's connectivity check) needs. */
class RemoteDomainTest {
    private val wall0 = 1_796_126_400_000L

    private fun domain(value: String) = FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str(value)))

    private fun addBlock(host: String) = CommandParser.parse(
        "c1",
        mapOf(
            "type" to FsValue.Str("add_block"), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
            "createdAt" to FsValue.Int64(wall0), "createdBy" to FsValue.Str("nell"), "target" to domain(host),
        ),
        wall0,
    ).decision

    private val protectedHosts = listOf(
        "googleapis.com", "google.com", "gstatic.com", "googleusercontent.com", "firebaseio.com", "firebaseapp.com",
        "identitytoolkit.googleapis.com", "securetoken.googleapis.com", "firestore.googleapis.com",
        "connectivitycheck.gstatic.com", "clients3.google.com", "connectivitycheck.android.com",
        "android.googleapis.com", "play.googleapis.com", "mtalk.google.com", "android.clients.google.com",
    )

    @Test fun blockingGoogleapisOrGoogleRemotelyIsIgnored() {
        assertTrue(addBlock("googleapis.com") is CommandDecision.Ignore)
        assertTrue(addBlock("google.com") is CommandDecision.Ignore)
        for (host in protectedHosts) assertTrue(host, addBlock(host) is CommandDecision.Ignore)
        // Parents of a protected host are ignored too (android.com is the parent of connectivitycheck.android.com).
        assertTrue(addBlock("android.com") is CommandDecision.Ignore)
    }

    @Test fun otherSitesAndUnrelatedSubdomainsStillApply() {
        for (host in listOf("reddit.com", "news.google.com", "notgoogle.com", "googleapis.co")) {
            assertTrue(host, addBlock(host) is CommandDecision.Apply)
            assertTrue(host, Domain.isRemotelyBlockable(host))
        }
    }

    @Test fun focusWindowsDropProtectedSites() {
        val fields = mapOf(
            "type" to FsValue.Str("focus_window"), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
            "createdAt" to FsValue.Int64(wall0), "createdBy" to FsValue.Str("nell"),
            "startsAt" to FsValue.Int64(wall0), "endsAt" to FsValue.Int64(wall0 + 3_600_000),
            "approvedProposalId" to FsValue.Str("p"),
            "targets" to FsValue.Arr(listOf(domain("google.com"), domain("x.com"))),
        )
        val spec = ((CommandParser.parse("f1", fields, wall0).decision as CommandDecision.Apply).command as RemoteCommand.StartFocus).spec
        assertEquals(listOf(BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), spec.targets)
        val onlyGoogle = fields + ("targets" to FsValue.Arr(listOf(domain("googleapis.com"))))
        assertTrue(CommandParser.parse("f2", onlyGoogle, wall0).decision is CommandDecision.Ignore)
    }

    @Test fun theRemoteTargetRefusesThemAndLocalBlocksKeepTheirRules() {
        val g = GateController(BlockList(), 1) {}
        val remote = GateStrengthenTarget(g, monoClock = { 0L })
        assertFalse(remote.remoteAddDomain("googleapis.com"))
        assertFalse(remote.remoteAddDomain("google.com"))
        val google = BlockTarget(BlockTarget.Kind.DOMAIN, "google.com")
        val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")
        assertFalse(remote.remoteAddFocusWindow(FocusWindowSpec("f0", "p", listOf(google), wall0, wall0 + 3_600_000)))
        assertTrue(remote.remoteAddFocusWindow(FocusWindowSpec("f1", "p", listOf(google, x), wall0, wall0 + 3_600_000)))
        assertEquals(listOf(x), g.list.focusWindows.single().targets)
        assertTrue(g.list.items.isEmpty())
        // Blocks you add yourself keep the existing rules.
        assertTrue(g.addDomain("google.com"))
        assertTrue(g.addDomain("googleapis.com"))
        g.turnOn()
        val e = g.enforcement(0)
        assertTrue("google.com" in e.filterDomains && "googleapis.com" in e.filterDomains)
    }

    @Test fun aListedFocusWindowNeverFiltersAProtectedSite() {
        val spec = FocusWindowSpec("f1", "p", listOf(BlockTarget(BlockTarget.Kind.DOMAIN, "googleapis.com"), BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")), wall0, wall0 + 3_600_000)
        // Written straight to the list, the way an older version could have stored it.
        val list = BlockList().withFocus(FocusWindow.from(spec, 0, 1)!!)!!
        val e = EnforcementPolicy.compute(list, 0, 1)
        assertTrue("x.com" in e.filterDomains)
        assertFalse("googleapis.com" in e.filterDomains)
    }
}
