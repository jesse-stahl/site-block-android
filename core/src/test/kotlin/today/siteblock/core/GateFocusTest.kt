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
    private fun spec(id: String = "f1", start: Long = 0, length: Long = hour, targets: List<BlockTarget> = listOf(x, insta)) =
        FocusWindowSpec(id, "prop001", targets, wall0 + start, wall0 + start + length)

    @Test fun aFocusWindowEnforcesWhileBlockingIsOffAndEndsByItself() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), now = 0, wallNow = wall0))
        val e = g.enforcement(0, wall0)
        assertFalse(e.blockingOn)
        assertTrue(e.focusActive && e.enforcing && e.guardActive && e.filterActive)
        assertEquals(setOf("com.instagram.android"), e.appPackages)
        assertTrue("x.com" in e.filterDomains)
        assertEquals(g.list, saved.last())
        g.tick(hour, wall0 + hour)
        assertTrue(g.list.focusWindows.isEmpty())
        assertEquals(Enforcement.OFF, g.enforcement(hour, wall0 + hour))
    }

    @Test fun aWindowStartsOnTime() {
        val g = gate()
        g.addFocusWindow(spec(start = 30 * min), 0, wall0)
        assertEquals(Enforcement.OFF, g.enforcement(0, wall0))
        assertTrue(g.enforcement(30 * min, wall0 + 30 * min).focusActive)
    }

    @Test fun movingTheClockForwardDoesNotEndItEarly() {
        val g = gate()
        g.addFocusWindow(spec(), 0, wall0)
        g.tick(10 * min, wall0 + 5 * hour)
        assertEquals(1, g.list.focusWindows.size)
        assertTrue(g.enforcement(10 * min, wall0 + 5 * hour).focusActive)
    }

    @Test fun afterARebootTheWallClockDecides() {
        val g = gate()
        g.addFocusWindow(spec(), 0, wall0)
        val rebooted = GateController(g.list, 2) { saved += it }
        rebooted.tick(1 * min, wall0 + 30 * min)
        assertEquals(1, rebooted.list.focusWindows.size)
        rebooted.tick(2 * min, wall0 + hour)
        assertTrue(rebooted.list.focusWindows.isEmpty())
    }

    @Test fun endingEarlyTakesTheGate() {
        val g = gate()
        g.addFocusWindow(spec(length = 4 * hour), 0, wall0)
        assertTrue(g.requestEndFocus("f1", 0))
        assertEquals(PendingWeaken.EndFocus("f1"), g.pending)
        assertFalse(g.completePending(PendingWeaken.EndFocus("f1"), 4 * min))
        assertEquals(1, g.list.focusWindows.size)
        assertTrue(g.completePending(PendingWeaken.EndFocus("f1"), 6 * min))
        assertTrue(g.list.focusWindows.isEmpty())
        assertFalse(g.requestEndFocus("nope", 7 * min))
    }

    @Test fun turningBlockingOffKeepsTheWindow() {
        val g = gate(BlockList(blockingOn = true).withDomain("reddit.com")!!)
        g.addFocusWindow(spec(length = 4 * hour), 0, wall0)
        g.requestTurnOff(0)
        assertTrue(g.completePending(PendingWeaken.TurnOff, 6 * min))
        val e = g.enforcement(6 * min, wall0 + 6 * min)
        assertFalse(e.blockingOn)
        assertTrue(e.focusActive)
        assertTrue("x.com" in e.filterDomains)
        assertFalse("reddit.com" in e.filterDomains)
    }

    @Test fun windowsAreDedupedCheckedAndCapped() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), 0, wall0))
        assertTrue(g.addFocusWindow(spec(), 0, wall0))
        assertEquals(1, g.list.focusWindows.size)
        assertFalse(g.addFocusWindow(spec("old", start = -2 * hour), 0, wall0))
        assertFalse(g.addFocusWindow(spec("long", length = 13 * hour), 0, wall0))
        assertFalse(g.addFocusWindow(spec("empty", targets = emptyList()), 0, wall0))
        for (i in 1 until FocusWindow.MAX_WINDOWS) assertTrue(g.addFocusWindow(spec("w$i"), 0, wall0))
        assertFalse(g.addFocusWindow(spec("one-too-many"), 0, wall0))
    }

    @Test fun focusWindowsSurviveSaving() {
        val g = gate()
        g.addFocusWindow(spec(), 0, wall0)
        assertEquals(g.list, BlockListCodec.decode(BlockListCodec.encode(g.list)))
    }

    @Test fun theRemoteTargetOnlyStrengthens() {
        val g = gate(BlockList().withDomain("reddit.com")!!)
        g.pause("site:reddit.com")
        val remote = GateStrengthenTarget(g, monoClock = { 0L }, wallClock = { wall0 })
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

    @Test fun movingTheClockBackDoesNotPauseAnActiveWindow() {
        val g = gate()
        g.addFocusWindow(spec(), 0, wall0)
        assertTrue(g.enforcement(10 * min, wall0 - 5 * hour).focusActive)
        val rebooted = GateController(g.list, 2) { saved += it }
        assertFalse(rebooted.enforcement(1 * min, wall0 - 5 * hour).focusActive)
    }

    @Test fun timersAreLockedWhileAWindowIsListed() {
        val g = gate()
        g.addFocusWindow(spec(start = 30 * min), 0, wall0)
        assertFalse(g.canChangeSettings)
        assertFalse(g.setWaitMinutes(60))
        g.tick(90 * min, wall0 + 90 * min)
        assertTrue(g.canChangeSettings)
    }
}
