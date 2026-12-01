package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.usage.UsageMeter
import today.siteblock.core.usage.UsageUpload

/** A failing usage upload or a clock set back must not stop commands, the heartbeat or usage. */
class SyncResilienceTest {
    private val wall0 = 1_796_126_400_000L
    private val day = 86_400_000L

    private class Api : FirestoreApi {
        var failUsage = false
        var queried = 0
        var heartbeats = 0
        var usageWrites = 0

        override fun commit(writes: List<FsWrite>) {
            if (failUsage && writes.any { it.path.contains("/usage/") }) throw SyncException("denied", 403)
            heartbeats += writes.count { it.path == "devices/android" }
            usageWrites += writes.count { it.path.contains("/usage/") }
        }

        override fun ackedIds(ids: List<String>): Set<String> = emptySet()

        override fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage {
            queried++
            val doc = FsDocument(
                "c1",
                mapOf(
                    "type" to FsValue.Str("blocking_on"), "devices" to FsValue.Arr(listOf(FsValue.Str("android"))),
                    "createdAt" to FsValue.Int64(1_796_126_400_000L), "createdBy" to FsValue.Str("nell"),
                ),
            )
            return CommandPage(listOf(doc), 1_796_126_400_000L)
        }
    }

    private class Mem : SyncStateStore {
        var s = SyncState()
        override fun load() = s
        override fun save(state: SyncState) { s = state }
    }

    private class Target : StrengthenOnlyTarget {
        val calls = mutableListOf<String>()
        override fun remoteAddDomain(host: String): Boolean { calls += "domain $host"; return true }
        override fun remoteAddApp(packageId: String): Boolean { calls += "app $packageId"; return true }
        override fun remoteTurnOn(): Boolean { calls += "on"; return true }
        override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean { calls += "focus ${spec.id}"; return true }
    }

    /** One pass the way SyncRunner runs it. */
    private fun pass(engine: SyncEngine, target: StrengthenOnlyTarget, uploads: List<UsageUpload>?) {
        try {
            val pulled = engine.pull(uploads)
            engine.finish(SyncEngine.applyAll(pulled.commands, target, pulled.serverNowMs), pulled.usageError)
        } catch (e: SyncException) {
            engine.fail(e.message ?: "failed")
        }
    }

    @Test fun aFailingUsageUploadStillFetchesAndAppliesCommandsEveryPass() {
        val api = Api().apply { failUsage = true }
        val target = Target()
        val engine = SyncEngine(api, Mem(), "v", "proj") { wall0 }
        repeat(3) {
            val uploads = if (engine.usageDue()) listOf(UsageUpload("2026-12-01T12", mapOf("a.b" to 5), emptyMap(), 1)) else null
            pass(engine, target, uploads)
        }
        assertEquals(3, api.queried)
        assertEquals(listOf("on"), target.calls)
        assertEquals(listOf("c1"), engine.state.seen)
        // The failure is reported, and the usage stays due so the next pass tries again.
        assertTrue(engine.state.lastError.orEmpty().contains("denied"))
        assertTrue(engine.usageDue())
        api.failUsage = false
        pass(engine, target, listOf(UsageUpload("2026-12-01T12", mapOf("a.b" to 5), emptyMap(), 1)))
        assertNull(engine.state.lastError)
    }

    @Test fun theHeartbeatGoesUpOnEveryPass() {
        val api = Api()
        val engine = SyncEngine(api, Mem(), "v", "proj") { wall0 }
        pass(engine, Target(), emptyList())
        pass(engine, Target(), null)
        pass(engine, Target(), null)
        assertEquals(3, api.heartbeats)
    }

    @Test fun aClockSetBackStillSendsTheHeartbeatAndUsage() {
        val api = Api()
        var now = wall0
        val engine = SyncEngine(api, Mem(), "v", "proj") { now }
        pass(engine, Target(), emptyList())
        now -= 7 * day // the clock is set back a week
        assertTrue(engine.usageDue())
        val meter = UsageMeter()
        meter.startCollecting(wall0)
        assertTrue(meter.record("com.example.app", "reddit.com", 5, now))
        val uploads = meter.pendingUploads(now)
        assertEquals(1, uploads.size)
        pass(engine, Target(), uploads)
        assertEquals(2, api.heartbeats)
        assertEquals(1, api.usageWrites)
    }
}
