package today.siteblock.core.sync

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.BlockList
import today.siteblock.core.GateController
import today.siteblock.core.GateStrengthenTarget
import today.siteblock.core.PendingWeaken

/**
 * A command handled here must never apply again, whatever fails in between: a dropped ack, lost sync state or a switch
 * to another Firebase project and back. Re-applying one could undo what Jesse ended or removed through the gate.
 */
class ReplaySafetyTest {
    private val min = 60_000L
    private val hour = 60 * min
    private val day = 24 * hour
    /** 2026-12-01 12:00 UTC. */
    private val wall0 = 1_796_126_400_000L

    /** Like Firestore: acks are create-only; [failAcks] drops that many ack writes as if offline. */
    private class Api(var docs: List<FsDocument>, var server: Long) : FirestoreApi {
        var failAcks = 0
        var ackStatus: Int? = null
        val acks = linkedMapOf<String, String>()
        val ackReads = mutableListOf<List<String>>()

        override fun commit(writes: List<FsWrite>) {
            val ackWrites = writes.filter { it.path.startsWith("devices/android/acks/") }
            if (ackWrites.isEmpty()) return
            if (failAcks > 0) { failAcks--; throw IOException("net drop") }
            ackStatus?.let { throw SyncException("denied", it) }
            for (w in ackWrites) {
                val id = w.path.substringAfterLast('/')
                if (id in acks) throw SyncException("exists", 409)
                acks[id] = w.fields["result"]?.asString.orEmpty()
            }
        }

        override fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage =
            CommandPage(docs.filter { it.fields["createdAt"]!!.asLong!! >= sinceCreatedAt }, server)

        override fun ackedIds(ids: List<String>): Set<String> {
            ackReads += ids
            return acks.keys.intersect(ids.toSet())
        }
    }

    private class Mem : SyncStateStore {
        var s = SyncState()
        override fun load() = s
        override fun save(state: SyncState) { s = state }
    }

    /** One pass the way SyncRunner runs it. */
    private fun pass(engine: SyncEngine, target: StrengthenOnlyTarget) {
        try {
            val p = engine.pull(null)
            engine.finish(SyncEngine.applyAll(p.commands, target, p.serverNowMs), p.usageError)
        } catch (e: Exception) {
            engine.fail(e.message ?: "failed")
        }
    }

    private fun base(type: String, created: Long) = mutableMapOf<String, FsValue>(
        "type" to FsValue.Str(type), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
        "createdAt" to FsValue.Int64(created), "createdBy" to FsValue.Str("nell"),
    )

    private fun addBlock(id: String, host: String, created: Long) =
        FsDocument(id, base("add_block", created).apply { put("target", FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str(host)))) })

    private fun focus(id: String, created: Long) = FsDocument(
        id,
        base("focus_window", created).apply {
            put("startsAt", FsValue.Int64(created)); put("endsAt", FsValue.Int64(created + 4 * hour))
            put("approvedProposalId", FsValue.Str("p1"))
            put("targets", FsValue.Arr(listOf(FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str("x.com"))))))
        },
    )

    @Test fun aDroppedAckDoesNotBringBackAFocusWindowEndedThroughTheGate() {
        val api = Api(listOf(focus("f1", wall0)), wall0).apply { failAcks = 1 }
        var mono = 0L
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { mono })
        val store = Mem()
        val engine = SyncEngine(api, store, "v", "p") { wall0 }
        pass(engine, target)
        assertEquals(1, gate.list.focusWindows.size)
        // Handled (and saved) even though its ack didn't go out.
        assertEquals(listOf("f1"), store.s.seen)
        assertTrue(api.acks.isEmpty())
        // Jesse ends it through the full gate.
        assertTrue(gate.requestEndFocus("f1", mono))
        mono = 6 * min
        assertTrue(gate.completePending(PendingWeaken.EndFocus("f1"), mono))
        assertTrue(gate.list.focusWindows.isEmpty())
        // The next pass (10 minutes later by the server) sends the queued ack and doesn't re-add the window.
        mono = 10 * min
        api.server = wall0 + 10 * min
        pass(engine, target)
        assertTrue(gate.list.focusWindows.isEmpty())
        assertEquals(mapOf("f1" to "applied"), api.acks)
    }

    @Test fun aProjectSwitchAndBackDoesNotReapplyWhatWasRemovedThroughTheGate() {
        val old = wall0 - 30 * day
        val on = FsDocument("o1", base("blocking_on", old + 1))
        val api = Api(listOf(addBlock("a1", "reddit.com", old), on), wall0)
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { 0L })
        // The phone has been syncing p for a month.
        val mem = Mem().apply { s = SyncState(projectId = "p", cursor = old - hour, seen = listOf("earlier")) }
        pass(SyncEngine(api, mem, "v", "p") { wall0 }, target)
        assertTrue(gate.list.blockingOn)
        assertEquals(1, gate.list.items.size)
        // Jesse turns blocking off and removes the site through the gate.
        assertTrue(gate.requestTurnOff(0))
        assertTrue(gate.completePending(PendingWeaken.TurnOff, 6 * min))
        val id = gate.list.items.single().id
        assertTrue(gate.requestRemove(id, 6 * min))
        assertTrue(gate.completePending(PendingWeaken.Remove(id), 12 * min))
        // Switch to project q (no pass there) and back to p.
        SyncEngine(api, mem, "v", "q") { wall0 }
        pass(SyncEngine(api, mem, "v", "p") { wall0 }, target)
        assertFalse(gate.list.blockingOn)
        assertTrue(gate.list.items.isEmpty())
    }
    @Test fun withNoSyncHistoryOldBlocksAreRefusedAndRecentOnesApplied() {
        val api = Api(
            listOf(
                addBlock("a1", "reddit.com", wall0 - 30 * day),
                FsDocument("o1", base("blocking_on", wall0 - 8 * day)),
                addBlock("a2", "x.com", wall0 - 1 * day),
            ),
            wall0,
        )
        val gate = GateController(BlockList(), 1) {}
        pass(SyncEngine(api, Mem(), "v", "p") { wall0 }, GateStrengthenTarget(gate, { 0L }))
        assertFalse(gate.list.blockingOn)
        assertEquals(listOf(listOf("x.com")), gate.list.items.map { it.domains })
        assertEquals(mapOf("a1" to "ignored", "o1" to "ignored", "a2" to "applied"), api.acks)
    }

    @Test fun oldBlocksStillApplyOnceThePhoneHasSyncHistory() {
        val api = Api(listOf(addBlock("a1", "x.com", wall0 - 1 * hour)), wall0)
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { 0L })
        val engine = SyncEngine(api, Mem(), "v", "p") { wall0 }
        pass(engine, target)
        // Offline for 10 days: what nell sent meanwhile still applies.
        api.docs = api.docs + addBlock("a2", "reddit.com", wall0 + 1 * day)
        api.server = wall0 + 10 * day
        pass(engine, target)
        assertEquals(2, gate.list.items.size)
    }

    @Test fun eachProjectKeepsItsOwnHandledIds() {
        val p = Api(listOf(addBlock("a1", "x.com", wall0 - hour)), wall0)
        val q = Api(listOf(addBlock("b1", "y.com", wall0 - hour)), wall0)
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { 0L })
        val mem = Mem()
        pass(SyncEngine(p, mem, "v", "p") { wall0 }, target)
        val inQ = SyncEngine(q, mem, "v", "q") { wall0 }
        assertTrue(inQ.projectChanged)
        pass(inQ, target)
        assertEquals(listOf("b1"), mem.s.seen)
        val back = SyncEngine(p, mem, "v", "p") { wall0 }
        assertTrue(back.projectChanged)
        assertEquals(listOf("a1"), back.state.seen)
        assertEquals(wall0 - hour, back.state.cursor)
        pass(back, target)
        assertEquals(listOf("a1"), mem.s.seen)
    }

    @Test fun lostSyncStateSkipsCommandsThisPhoneAlreadyAcked() {
        val api = Api(listOf(addBlock("a1", "reddit.com", wall0 - hour), FsDocument("o1", base("blocking_on", wall0 - hour + 1))), wall0)
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { 0L })
        pass(SyncEngine(api, Mem(), "v", "p") { wall0 }, target)
        assertTrue(gate.requestTurnOff(0))
        assertTrue(gate.completePending(PendingWeaken.TurnOff, 6 * min))
        val id = gate.list.items.single().id
        assertTrue(gate.requestRemove(id, 6 * min))
        assertTrue(gate.completePending(PendingWeaken.Remove(id), 12 * min))
        // sync-state.json is lost (unreadable): a fresh engine reads the acks before applying anything.
        val fresh = Mem()
        pass(SyncEngine(api, fresh, "v", "p") { wall0 }, target)
        assertFalse(gate.list.blockingOn)
        assertTrue(gate.list.items.isEmpty())
        assertEquals(listOf("a1", "o1"), api.ackReads.last())
        assertEquals(listOf("a1", "o1"), fresh.s.seen)
    }

    @Test fun aQueuedAckTheServerRefusesWith403Or409IsDone() {
        for (status in listOf(403, 409)) {
            val api = Api(listOf(addBlock("a1", "x.com", wall0 - hour)), wall0).apply { failAcks = 1 }
            val store = Mem()
            val engine = SyncEngine(api, store, "v", "p") { wall0 }
            val gate = GateController(BlockList(), 1) {}
            pass(engine, GateStrengthenTarget(gate, { 0L }))
            assertEquals(listOf(PendingAck("a1", "applied")), store.s.pendingAcks)
            assertTrue(store.s.lastError.orEmpty().contains("Ack failed"))
            api.ackStatus = status
            pass(engine, GateStrengthenTarget(gate, { 0L }))
            assertTrue(store.s.pendingAcks.isEmpty())
            assertEquals(null, store.s.lastError)
        }
    }

    @Test fun anotherFailureKeepsTheAckQueuedWithoutHoldingBackNewCommands() {
        val api = Api(listOf(addBlock("a1", "x.com", wall0 - hour)), wall0).apply { failAcks = 1 }
        val store = Mem()
        val engine = SyncEngine(api, store, "v", "p") { wall0 }
        val gate = GateController(BlockList(), 1) {}
        val target = GateStrengthenTarget(gate, { 0L })
        pass(engine, target)
        api.ackStatus = 500
        api.docs = api.docs + addBlock("a2", "y.com", wall0)
        pass(engine, target)
        assertEquals(2, gate.list.items.size)
        assertEquals(listOf("a1", "a2"), store.s.pendingAcks.map { it.id })
        api.ackStatus = null
        pass(engine, target)
        assertTrue(store.s.pendingAcks.isEmpty())
        assertEquals(mapOf("a1" to "applied", "a2" to "applied"), api.acks)
    }
}
