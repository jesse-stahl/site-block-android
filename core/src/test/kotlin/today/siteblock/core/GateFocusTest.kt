package today.siteblock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.FocusWindowSpec

class GateFocusTest {
    private val min = 60_000L
    private val hour = 60 * min
    /** 2026-12-01 12:00 UTC. */
    private val wall0 = 1_796_126_400_000L
    private val saved = mutableListOf<BlockList>()
    private val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")
    private val insta = BlockTarget(BlockTarget.Kind.APP, "com.instagram.android")

    private fun gate(list: BlockList = BlockList(), boot: Int = 1) = GateController(list, boot) { saved += it }
    /** Fetched when the server's clock read [wall0]. */
    private fun spec(id: String = "f1", start: Long = 0, length: Long = hour, targets: List<BlockTarget> = listOf(x, insta)) =
        FocusWindowSpec(id, "prop001", targets, wall0 + start, wall0 + start + length, createdAtMs = wall0, serverNowMs = wall0)

    @Test fun aFocusWindowEnforcesWhileBlockingIsOffAndEndsByItself() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), now = 0))
        val e = g.enforcement(0)
        assertFalse(e.blockingOn)
        assertTrue(e.focusActive && e.enforcing && e.guardActive && e.filterActive)
        assertEquals(setOf("com.instagram.android"), e.appPackages)
        assertTrue("x.com" in e.filterDomains)
        assertEquals(g.list, saved.last())
        g.tick(hour)
        assertTrue(g.list.focusWindows.isEmpty())
        assertEquals(Enforcement.OFF, g.enforcement(hour))
    }

    @Test fun aScheduledWindowGuardsTheUninstallAndAdminScreensBeforeItStarts() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(start = 2 * hour), 1_000))
        val e = g.enforcement(2_000)
        assertFalse(e.enforcing)
        assertTrue(e.appPackages.isEmpty() && !e.filterActive)
        assertFalse(g.canChangeSettings)
        // The settings guard is on while any window is listed, so it can't be unhooked before the window starts.
        assertTrue(e.guardActive)
        assertEquals(GuardRules.Verdict.BOUNCE, GuardRules.verdict("com.android.settings", listOf("SiteBlock", "Uninstall", "Force stop"), e))
        assertEquals(GuardRules.Verdict.BOUNCE, GuardRules.verdict("com.android.settings", listOf("SiteBlock", "Deactivate this device admin app"), e))
        assertTrue(g.enforcement(1_000 + 2 * hour).guardActive)
        // Once it is over the guard follows blocking again (off), even before a tick drops it from the list.
        assertFalse(g.enforcement(1_000 + 3 * hour).guardActive)
    }

    @Test fun aWindowStartsOnTime() {
        val g = gate()
        g.addFocusWindow(spec(start = 30 * min), 0)
        // Nothing is blocked yet; only the settings guard is on.
        assertEquals(Enforcement.OFF.copy(focusListed = true), g.enforcement(0))
        assertTrue(g.enforcement(30 * min).focusActive)
    }

    @Test fun theFirstTickCheckpointsProtectedTime() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(10 * min)
        assertEquals(10 * min, saved.last().focusWindows.single().elapsedMs)
        assertEquals(10 * min, saved.last().focusWindows.single().checkpointMonotonic)
    }

    @Test fun afterARebootItResumesFromTheCheckpointWithoutCountingDowntime() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(20 * min)
        // Reboot: the new boot's monotonic clock starts again near 0; the downtime isn't counted.
        val rebooted = GateController(g.list, 2) { saved += it }
        assertTrue(rebooted.enforcement(30 * min).focusActive)
        rebooted.tick(30 * min)
        assertEquals(20 * min, rebooted.list.focusWindows.single().elapsedMs)
        rebooted.tick(30 * min + 39 * min)
        assertEquals(1, rebooted.list.focusWindows.size)
        rebooted.tick(30 * min + 40 * min)
        assertTrue(rebooted.list.focusWindows.isEmpty())
    }

    @Test fun anUnknownBootCountsNoMoreThanTheMonotonicClockShows() {
        // Without BOOT_COUNT (0), a monotonic clock that went backwards means a reboot: nothing is counted.
        val g = gate(boot = 0)
        g.addFocusWindow(spec(), 50 * min)
        g.tick(55 * min)
        val rebooted = GateController(g.list, 0) { saved += it }
        rebooted.tick(1 * min)
        assertEquals(5 * min, rebooted.list.focusWindows.single().elapsedMs)
    }

    @Test fun aStoredDurationOver12HoursIsCapped() {
        val w = FocusWindow("f1", "p", listOf(x), wall0, wall0 + hour, durationMs = 20 * hour, checkpointMonotonic = 0, bootCount = 1)
        val g = gate(BlockList(focusWindows = listOf(w)))
        assertTrue(g.enforcement(12 * hour - 1).focusActive)
        g.tick(12 * hour)
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun anAlreadyOverWindowIsJudgedByTheServersClock() {
        val g = gate()
        // Over by the server's time: refused, whatever the phone's clock says.
        assertFalse(g.addFocusWindow(spec("late", start = -2 * hour), 0))
        // Delivered late (server says 30 minutes in): it runs to its real end, 30 more minutes.
        assertTrue(g.addFocusWindow(spec("mid", start = -30 * min), 0))
        g.tick(29 * min)
        assertEquals(1, g.list.focusWindows.size)
        g.tick(30 * min)
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun withoutAServerTimeItRunsTheFullRemainingLength() {
        val g = gate()
        // Created 10 minutes into a 1-hour window, no server time: starts now and runs the 50 minutes left at creation.
        val s = FocusWindowSpec("f1", "p", listOf(x), wall0, wall0 + hour, createdAtMs = wall0 + 10 * min, serverNowMs = null)
        assertTrue(g.addFocusWindow(s, 0))
        assertTrue(g.enforcement(0).focusActive)
        assertTrue(g.enforcement(50 * min - 1).focusActive)
        assertFalse(g.enforcement(50 * min).focusActive)
    }

    @Test fun endingEarlyTakesTheGate() {
        val g = gate()
        g.addFocusWindow(spec(length = 4 * hour), 0)
        assertTrue(g.requestEndFocus("f1", 0))
        assertEquals(PendingWeaken.EndFocus("f1"), g.pending)
        assertFalse(g.completePending(PendingWeaken.EndFocus("f1"), 4 * min))
        assertEquals(1, g.list.focusWindows.size)
        assertTrue(g.completePending(PendingWeaken.EndFocus("f1"), 6 * min))
        assertTrue(g.list.focusWindows.isEmpty())
        assertFalse(g.requestEndFocus("nope", 7 * min))
    }

    @Test fun aWindowEndedThroughTheGateIsNeverAddedAgain() {
        val g = gate()
        g.addFocusWindow(spec(length = 4 * hour), 0)
        g.requestEndFocus("f1", 0)
        assertTrue(g.completePending(PendingWeaken.EndFocus("f1"), 6 * min))
        assertEquals(listOf("f1"), saved.last().endedFocusIds)
        // The same command again (a replay) is refused; it survives a restart.
        assertFalse(g.addFocusWindow(spec(length = 4 * hour), 7 * min))
        assertFalse(GateController(BlockListCodec.decode(BlockListCodec.encode(g.list)), 1) {}.addFocusWindow(spec(length = 4 * hour), 0))
        assertTrue(g.addFocusWindow(spec(id = "f2", length = 4 * hour), 7 * min))
    }

    @Test fun theEndedWindowRecordIsCapped() {
        val many = (0 until FocusWindow.MAX_ENDED_IDS + 10).map { "e$it" }
        val list = BlockList(endedFocusIds = many).normalized()
        assertEquals(many.takeLast(FocusWindow.MAX_ENDED_IDS), list.endedFocusIds)
    }

    @Test fun turningBlockingOffKeepsTheWindow() {
        val g = gate(BlockList(blockingOn = true).withDomain("reddit.com")!!)
        g.addFocusWindow(spec(length = 4 * hour), 0)
        g.requestTurnOff(0)
        assertTrue(g.completePending(PendingWeaken.TurnOff, 6 * min))
        val e = g.enforcement(6 * min)
        assertFalse(e.blockingOn)
        assertTrue(e.focusActive)
        assertTrue("x.com" in e.filterDomains)
        assertFalse("reddit.com" in e.filterDomains)
    }

    @Test fun windowsAreDedupedCheckedAndCapped() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), 0))
        assertTrue(g.addFocusWindow(spec(), 0))
        assertEquals(1, g.list.focusWindows.size)
        assertFalse(g.addFocusWindow(spec("old", start = -2 * hour), 0))
        assertFalse(g.addFocusWindow(spec("long", length = 13 * hour), 0))
        assertFalse(g.addFocusWindow(spec("empty", targets = emptyList()), 0))
        for (i in 1 until FocusWindow.MAX_WINDOWS) assertTrue(g.addFocusWindow(spec("w$i"), 0))
        assertFalse(g.addFocusWindow(spec("one-too-many"), 0))
    }

    @Test fun focusWindowsSurviveSaving() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        assertEquals(g.list, BlockListCodec.decode(BlockListCodec.encode(g.list)))
    }

    @Test fun theRemoteTargetOnlyStrengthens() {
        val g = gate(BlockList().withDomain("reddit.com")!!)
        g.pause("site:reddit.com")
        val remote = GateStrengthenTarget(g, monoClock = { 0L })
        assertTrue(remote.remoteAddDomain("reddit.com"))
        assertFalse(g.list.isPaused("site:reddit.com"))
        assertTrue(remote.remoteAddDomain("x.com"))
        assertFalse(remote.remoteAddDomain("https://x.com/home"))
        assertFalse(remote.remoteAddApp("com.android.settings"))
        assertTrue(remote.remoteAddApp("com.instagram.android"))
        assertTrue(remote.remoteTurnOn())
        assertTrue(g.list.blockingOn)
        assertTrue(remote.remoteAddFocusWindow(spec()))
        assertEquals(listOf("reddit.com", "x.com"), g.list.items.flatMap { it.domains })
        assertNull(g.pending)
    }

    @Test fun aRebootDoesNotPauseAnActiveWindow() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(10 * min)
        val rebooted = GateController(g.list, 2) { saved += it }
        assertTrue(rebooted.enforcement(1 * min).focusActive)
    }

    @Test fun timersAreLockedWhileAWindowIsListed() {
        val g = gate()
        g.addFocusWindow(spec(start = 30 * min), 0)
        assertFalse(g.canChangeSettings)
        assertFalse(g.setWaitMinutes(60))
        g.tick(90 * min)
        assertTrue(g.canChangeSettings)
    }
}
