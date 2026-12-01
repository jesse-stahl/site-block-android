package today.siteblock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.sync.BlockTarget
import today.siteblock.core.sync.CommandCursor
import today.siteblock.core.sync.CommandPage
import today.siteblock.core.sync.FirestoreApi
import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.FsDocument
import today.siteblock.core.sync.FsValue
import today.siteblock.core.sync.FsWrite
import today.siteblock.core.sync.SyncEngine
import today.siteblock.core.sync.SyncState
import today.siteblock.core.sync.SyncStateStore

/**
 * Clock changes (with or without a reboot) must never end, pause or shorten a focus window. The gate has no wall-clock
 * input at all: a window runs on protected elapsed time, and its schedule comes from the server's clock.
 */
class FocusClockSafetyTest {
    private val min = 60_000L
    private val hour = 60 * min
    /** 2026-12-01 12:00 UTC. */
    private val wall0 = 1_796_126_400_000L
    private val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")

    private fun gate(list: BlockList = BlockList(), boot: Int = 1) = GateController(list, boot) {}

    /** Fetched when the server's clock read [wall0]. */
    private fun spec(start: Long = 0, length: Long = 4 * hour) =
        FocusWindowSpec("f1", "p", listOf(x), wall0 + start, wall0 + start + length, createdAtMs = wall0, serverNowMs = wall0)

    /** A Firestore whose replies carry the server's time [serverNow] and one focus window from [start] to [end]. */
    private class OneWindow(val serverNow: Long, val start: Long, val end: Long) : FirestoreApi {
        override fun commit(writes: List<FsWrite>) {}
        override fun ackedIds(ids: List<String>): Set<String> = emptySet()
        override fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage {
            val doc = FsDocument(
                "f1",
                mapOf(
                    "type" to FsValue.Str("focus_window"), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
                    "createdAt" to FsValue.Int64(start), "createdBy" to FsValue.Str("nell"),
                    "startsAt" to FsValue.Int64(start), "endsAt" to FsValue.Int64(end),
                    "approvedProposalId" to FsValue.Str("p"),
                    "targets" to FsValue.Arr(listOf(FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str("x.com"))))),
                ),
            )
            return CommandPage(if (after == null && sinceCreatedAt <= start) listOf(doc) else emptyList(), serverNow)
        }
    }

    private class Memory : SyncStateStore {
        var s = SyncState()
        override fun load() = s
        override fun save(state: SyncState) { s = state }
    }

    /** Syncs one 4-hour window (real time 0..4 h) to a fresh gate at monotonic 0 while the phone's clock is [skew] off. */
    private fun syncWithPhoneClockOff(skew: Long): GateController {
        val g = gate()
        val engine = SyncEngine(OneWindow(wall0, wall0, wall0 + 4 * hour), Memory(), "t", "nell-test") { wall0 + skew }
        val pulled = engine.pull(null)
        engine.finish(SyncEngine.applyAll(pulled.commands, GateStrengthenTarget(g, monoClock = { 0L })))
        return g
    }

    @Test fun aPhoneClock3HoursFastDoesNotShortenTheWindow() {
        val g = syncWithPhoneClockOff(3 * hour)
        g.tick(65 * min)
        assertEquals(1, g.list.focusWindows.size)
        assertTrue(g.enforcement(4 * hour - 1).focusActive)
        g.tick(4 * hour)
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun aPhoneClock5HoursFastStillRunsTheWholeWindow() {
        // The phone's clock is past the window's end when it arrives, but by the server's clock it has just started.
        val g = syncWithPhoneClockOff(5 * hour)
        assertTrue(g.enforcement(0).focusActive)
        g.tick(4 * hour - 1)
        assertEquals(1, g.list.focusWindows.size)
        g.tick(4 * hour)
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun aPhoneClockBehindDoesNotDelayOrLengthenTheWindow() {
        val g = syncWithPhoneClockOff(-5 * hour)
        assertTrue(g.enforcement(0).focusActive)
        g.tick(4 * hour)
        assertTrue(g.list.focusWindows.isEmpty())
    }

    @Test fun clockForwardPlusRebootKeepsTheWindow() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), 0))
        g.tick(10 * min)
        // Reboot (and the clock set 5 hours forward, then back: the gate can't see either).
        val rebooted = gate(g.list, boot = 2)
        rebooted.tick(1 * min)
        assertEquals(1, rebooted.list.focusWindows.size)
        assertTrue(rebooted.enforcement(2 * min).focusActive)
        // Over only after 4 h of protected time: 10 min before the reboot + 3 h 50 min after it (downtime not counted).
        rebooted.tick(1 * min + 3 * hour + 49 * min)
        assertEquals(1, rebooted.list.focusWindows.size)
        rebooted.tick(1 * min + 3 * hour + 50 * min)
        assertTrue(rebooted.list.focusWindows.isEmpty())
    }

    @Test fun clockBackPlusRebootKeepsTheWindowOn() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), 0))
        g.tick(5 * min)
        assertTrue(g.enforcement(5 * min).focusActive)
        // Reboot with the clock set back a day.
        val rebooted = gate(g.list, boot = 2)
        assertTrue(rebooted.enforcement(1 * min).focusActive)
        rebooted.tick(1 * min)
        assertTrue(rebooted.enforcement(1 * min).focusActive)
        assertEquals(1, rebooted.list.focusWindows.size)
    }

    @Test fun aClockSetBackCannotKeepAWindowPast12Hours() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(length = 12 * hour), 0))
        // The clock is set back a day during the window; only protected time counts, so it still ends at 12 h.
        g.tick(11 * hour)
        assertTrue(g.enforcement(11 * hour).focusActive)
        g.tick(12 * hour)
        assertTrue(g.list.focusWindows.isEmpty())
        assertFalse(g.enforcement(12 * hour).focusActive)
    }

    @Test fun pausingTheWebFilterWorksWhenOnlyAFocusWindowFilters() {
        val g = gate()
        assertTrue(g.addFocusWindow(spec(), 0))
        assertTrue(g.enforcement(1 * min).filterActive)
        assertTrue(g.requestPauseFilter(PauseDuration.MIN_15, 1 * min))
        assertEquals(PendingWeaken.PauseFilter(PauseDuration.MIN_15), g.pending)
        assertFalse(g.completePending(PendingWeaken.PauseFilter(PauseDuration.MIN_15), 4 * min))
        assertTrue(g.completePending(PendingWeaken.PauseFilter(PauseDuration.MIN_15), 6 * min))
        assertTrue(g.enforcement(6 * min).filterPaused)
    }
}
