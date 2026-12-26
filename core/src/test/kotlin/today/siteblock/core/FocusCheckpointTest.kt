package today.siteblock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.CommandDecision
import today.siteblock.core.sync.CommandParser
import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.FsValue
import today.siteblock.core.sync.SyncEngine

/**
 * How a listed focus window is saved (at most once a minute, on every change, and on demand at shutdown), how far
 * ahead one may be scheduled, and how a sync re-anchors it against the server's time (ends only ever move later).
 */
class FocusCheckpointTest {
    private val sec = 1_000L
    private val min = 60 * sec
    private val hour = 60 * min
    private val day = 24 * hour
    /** 2026-12-01 12:00 UTC. */
    private val wall0 = 1_796_126_400_000L
    private val saved = mutableListOf<BlockList>()
    private val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")

    private fun gate(boot: Int = 1) = GateController(BlockList(), boot) { saved += it }

    /** Fetched when the server's clock read [wall0]. */
    private fun spec(id: String = "f1", start: Long = 0, length: Long = hour) =
        FocusWindowSpec(id, "p", listOf(x), wall0 + start, wall0 + start + length, createdAtMs = wall0, serverNowMs = wall0)

    // ---- checkpoint pacing ----

    @Test fun whileAWindowIsListedTheListIsSavedAtMostOncePerMinute() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        saved.clear()
        for (t in 1..4) g.tick(t * 15 * sec) // 15 s .. 60 s: only the first tick saves
        assertEquals(1, saved.size)
        assertEquals(15 * sec, saved.last().focusWindows.single().elapsedMs)
        g.tick(75 * sec) // a minute after the last save
        assertEquals(2, saved.size)
        assertEquals(75 * sec, saved.last().focusWindows.single().elapsedMs)
    }

    @Test fun aWindowEndingIsSavedRightAway() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(hour - 10 * sec)
        saved.clear()
        g.tick(hour)
        assertEquals(1, saved.size)
        assertTrue(saved.last().focusWindows.isEmpty())
    }

    @Test fun checkpointingOnShutdownSavesWithinTheMinute() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(15 * sec)
        saved.clear()
        g.checkpointFocus(40 * sec)
        assertEquals(40 * sec, saved.single().focusWindows.single().elapsedMs)
        // Nothing listed: nothing to save.
        val empty = gate()
        saved.clear()
        empty.checkpointFocus(0)
        assertTrue(saved.isEmpty())
    }

    @Test fun theFirstTickAfterARebootCheckpointsRightAway() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        g.tick(20 * min)
        val rebooted = GateController(g.list, 2) { saved += it }
        saved.clear()
        rebooted.tick(5 * sec)
        assertEquals(2, saved.single().focusWindows.single().bootCount)
        assertEquals(20 * min, saved.single().focusWindows.single().elapsedMs)
    }

    // ---- lead time ----

    @Test fun aWindowMoreThan7DaysAheadIsRefused() {
        val g = gate()
        assertFalse(g.addFocusWindow(spec("far", start = 7 * day + min), 0))
        assertTrue(g.addFocusWindow(spec("ok", start = 7 * day), 0))
        val fields = mapOf(
            "type" to FsValue.Str("focus_window"), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
            "createdAt" to FsValue.Int64(wall0), "createdBy" to FsValue.Str("nell"),
            "startsAt" to FsValue.Int64(wall0 + 7 * day + min), "endsAt" to FsValue.Int64(wall0 + 7 * day + hour),
            "approvedProposalId" to FsValue.Str("p"),
            "targets" to FsValue.Arr(listOf(FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str("x.com"))))),
        )
        // Judged by the server's time, or (without one) by when nell created it.
        assertTrue(CommandParser.parse("f1", fields, wall0).decision is CommandDecision.Ignore)
        assertTrue(CommandParser.parse("f1", fields, null).decision is CommandDecision.Ignore)
        assertTrue(CommandParser.parse("f1", fields, wall0 + 2 * min).decision is CommandDecision.Apply)
    }

    // ---- re-anchoring against the server's time ----

    @Test fun aSyncMovesARunningWindowsEndLaterToMatchTheServer() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        // 30 protected minutes counted, but the server says only 10 minutes passed: 50 minutes are left, not 30.
        assertTrue(g.reanchorFocus(serverNowMs = wall0 + 10 * min, now = 30 * min))
        assertEquals(50 * min, g.list.focusWindows.single().remainingMs(30 * min, 1))
        assertEquals(g.list, saved.last())
        assertTrue(g.enforcement(80 * min - 1).focusActive)
        assertFalse(g.enforcement(80 * min).focusActive)
    }

    @Test fun aSyncNeverMovesAnEndEarlier() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        val before = g.list
        // The phone was off for 20 minutes (not counted), so it ends later than the server's end. That stays.
        assertFalse(g.reanchorFocus(serverNowMs = wall0 + 50 * min, now = 30 * min))
        // Past the end by the server's time: still nothing changes; it ends by itself.
        assertFalse(g.reanchorFocus(serverNowMs = wall0 + 2 * hour, now = 30 * min))
        assertEquals(before, g.list)
        assertEquals(30 * min, g.list.focusWindows.single().remainingMs(30 * min, 1))
    }

    @Test fun aScheduledWindowKeepsItsStartAndOnlyItsEndMovesLater() {
        val g = gate()
        g.addFocusWindow(spec(start = hour), 0) // 13:00-14:00, received at 12:00
        // At 30 protected minutes the server says 12:10: it should end 110 minutes from now, not 90.
        assertTrue(g.reanchorFocus(serverNowMs = wall0 + 10 * min, now = 30 * min))
        assertFalse(g.enforcement(60 * min - 1).focusActive)
        assertTrue(g.enforcement(60 * min).focusActive)
        assertTrue(g.enforcement(140 * min - 1).focusActive)
        assertFalse(g.enforcement(140 * min).focusActive)
    }

    @Test fun reanchoringNeverStretchesAWindowPast12Hours() {
        val g = gate()
        g.addFocusWindow(spec(length = 12 * hour), 0)
        // A server time 5 hours behind would ask for 18 hours in all: it stays at 12.
        assertFalse(g.reanchorFocus(serverNowMs = wall0 - 5 * hour, now = hour))
        assertEquals(11 * hour, g.list.focusWindows.single().remainingMs(hour, 1))
        val g2 = gate()
        g2.addFocusWindow(spec(length = 10 * hour), 0)
        assertTrue(g2.reanchorFocus(serverNowMs = wall0 - 5 * hour, now = hour))
        assertEquals(11 * hour, g2.list.focusWindows.single().remainingMs(hour, 1))
    }

    @Test fun anOverWindowIsNotRevived() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        assertFalse(g.reanchorFocus(serverNowMs = wall0 + 10 * min, now = hour))
    }

    @Test fun eachSyncPassReanchorsThroughTheStrengthenOnlyTarget() {
        val g = gate()
        g.addFocusWindow(spec(), 0)
        val remote = GateStrengthenTarget(g, monoClock = { 30 * min })
        SyncEngine.applyAll(emptyList(), remote, serverNowMs = wall0 + 10 * min)
        assertEquals(50 * min, g.list.focusWindows.single().remainingMs(30 * min, 1))
        // No server time: nothing to anchor to.
        val g2 = gate()
        g2.addFocusWindow(spec(), 0)
        val before = g2.list
        SyncEngine.applyAll(emptyList(), GateStrengthenTarget(g2, monoClock = { 30 * min }), serverNowMs = null)
        assertEquals(before, g2.list)
    }
}
