package today.siteblock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.FocusWindowSpec

/**
 * Time the phone is off before a window starts isn't counted, so its start would drift later. A sync pulls the start
 * back to the server's time (never later), while the window still runs its full length and never ends before nell's end.
 */
class FocusStartShiftTest {
    private val min = 60_000L
    private val hour = 60 * min
    /** 2026-12-01 18:00 UTC by the server. */
    private val wall0 = 1_796_126_400_000L
    private val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")

    /** A 20:00-22:00 window that arrived at 18:00 (server time), at elapsed 10 h of boot 1. Off 18:01-20:00. */
    private fun poweredOffUntil8pm(): GateController {
        val g = GateController(BlockList(), 1) {}
        val arrive = 10 * hour
        assertTrue(g.addFocusWindow(FocusWindowSpec("f1", "p", listOf(x), wall0 + 2 * hour, wall0 + 4 * hour, wall0, wall0), arrive))
        g.tick(arrive + 1 * min)
        g.checkpointFocus(arrive + 1 * min) // clean shutdown at 18:01
        val b2 = GateController(g.list, 2) {}
        b2.tick(1 * min) // boot 2, app up at elapsed 1 min (20:00)
        return b2
    }

    @Test fun powerOffBeforeTheStartDoesNotShiftTheWindowPastItsApprovedTime() {
        val g = poweredOffUntil8pm()
        var now = 1 * min
        assertFalse(g.enforcement(now).focusActive)
        assertTrue(g.reanchorFocus(wall0 + 2 * hour + 1 * min, now)) // sync at 20:01
        assertTrue(g.enforcement(now).focusActive)
        now += 60 * min
        g.tick(now)
        g.reanchorFocus(wall0 + 3 * hour + 1 * min, now) // 21:01
        assertTrue(g.enforcement(now).focusActive)
        now += 58 * min
        g.tick(now)
        g.reanchorFocus(wall0 + 3 * hour + 59 * min, now) // 21:59
        assertTrue(g.enforcement(now).focusActive)
        // It ends at about 22:00 (here 22:01: the full two hours from its start), never earlier than nell's end.
        val remaining = g.list.focusWindows.single().remainingMs(now, 2)
        assertTrue("remaining $remaining", remaining in 1 * min..3 * min)
        now += 3 * min
        g.tick(now)
        assertFalse(g.enforcement(now).focusActive) // 22:02
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun powerOffBeforeTheStartStillStartsOnTimeWhenSyncedEarly() {
        val g = poweredOffUntil8pm()
        // Synced at 19:00 instead (the phone was off 18:01-19:00): one hour to go, not two.
        assertTrue(g.reanchorFocus(wall0 + 1 * hour, 1 * min))
        assertFalse(g.enforcement(1 * min + 60 * min - 1).focusActive)
        assertTrue(g.enforcement(1 * min + 60 * min).focusActive)
        assertTrue(g.enforcement(1 * min + 180 * min - 1).focusActive)
        assertFalse(g.enforcement(1 * min + 180 * min).focusActive)
    }

    @Test fun aServerTimeBeforeThePhonesCountNeverDelaysTheStart() {
        val g = GateController(BlockList(), 1) {}
        g.addFocusWindow(FocusWindowSpec("f1", "p", listOf(x), wall0 + hour, wall0 + 2 * hour, wall0, wall0), 0)
        val before = g.list.focusWindows.single().startDelayMs
        // At 50 protected minutes the server says only 12:10: the start stays at 60 minutes.
        g.reanchorFocus(wall0 + 10 * min, 50 * min)
        assertEquals(before, g.list.focusWindows.single().startDelayMs)
    }
}
