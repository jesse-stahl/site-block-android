package today.siteblock.core.sync

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import today.siteblock.core.usage.UsageMeter

class SyncEngineTest {
    private val wall0 = 1_796_126_400_000L

    private class FakeApi : FirestoreApi {
        val writes = mutableListOf<List<FsWrite>>()
        var docs = listOf<FsDocument>()
        val queries = mutableListOf<Long>()
        var ackStatus: Int? = null
        var offline = false

        override fun commit(writes: List<FsWrite>) {
            if (offline) throw IOException("offline")
            val status = ackStatus
            if (status != null && writes.any { it.mustNotExist }) throw SyncException("denied", status)
            this.writes.add(writes)
        }

        override fun commands(sinceCreatedAt: Long, limit: Int): List<FsDocument> {
            if (offline) throw IOException("offline")
            queries += sinceCreatedAt
            return docs.filter { (it.fields["createdAt"]?.asLong ?: 0) >= sinceCreatedAt }
        }

        val acks: Map<String, String?>
            get() = writes.flatten().filter { it.mustNotExist }.associate { it.path.substringAfterLast('/') to it.fields["result"]?.asString }
    }

    private class FakeTarget : StrengthenOnlyTarget {
        val calls = mutableListOf<String>()
        var appResult = true
        override fun remoteAddDomain(host: String): Boolean { calls += "domain $host"; return true }
        override fun remoteAddApp(packageId: String): Boolean { calls += "app $packageId"; return appResult }
        override fun remoteTurnOn(): Boolean { calls += "on"; return true }
        override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean { calls += "focus ${spec.id}"; return true }
    }

    private class MemoryState : SyncStateStore {
        var state = SyncState()
        override fun load(): SyncState = state
        override fun save(state: SyncState) { this.state = state }
    }

    private fun command(id: String, type: String, devices: List<String> = listOf("mac", "android"), createdAt: Long = 10_000_000, extra: Map<String, FsValue> = emptyMap()) =
        FsDocument(
            id,
            mapOf(
                "type" to FsValue.Str(type), "devices" to FsValue.Arr(devices.map { FsValue.Str(it) }),
                "createdAt" to FsValue.Int64(createdAt), "createdBy" to FsValue.Str("nell"),
            ) + extra,
        )

    private fun domain(value: String) = mapOf("target" to FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str(value))))

    /** One full pass the way the app runs it: pull (IO), applyAll (main), finish (IO). */
    private fun run(engine: SyncEngine, target: StrengthenOnlyTarget, meter: UsageMeter? = null, now: Long = wall0) {
        val uploads = if (engine.usageDue(now)) meter?.pendingUploads(now) ?: emptyList() else null
        val pulled = engine.pull(uploads)
        meter?.markUploaded(pulled.uploaded)
        engine.finish(SyncEngine.applyAll(pulled.commands, target))
    }

    @Test fun heartbeatAndUsageGoUpFirstThenEvery15Minutes() {
        val api = FakeApi()
        var now = wall0
        val engine = SyncEngine(api, MemoryState(), "0.2.0") { now }
        val meter = UsageMeter()
        meter.record("com.android.chrome", "https://m.reddit.com/r/x?q=1", 5, wall0)
        run(engine, FakeTarget(), meter, now)
        assertEquals(FsWrite("devices/android", mapOf("kind" to FsValue.Str("android"), "appVersion" to FsValue.Str("0.2.0")), serverTimeField = "lastSeenAt"), api.writes[0][0])
        val usage = api.writes[1][0]
        assertEquals("devices/android/usage/2026-12-01T12", usage.path)
        assertEquals(setOf("hour", "apps", "domains"), usage.fields.keys)
        assertEquals("submittedAt", usage.serverTimeField)
        assertEquals(FsValue.MapV(mapOf("m.reddit.com" to FsValue.Int64(5))), usage.fields["domains"])
        assertEquals(FsValue.MapV(mapOf("com.android.chrome" to FsValue.Int64(5))), usage.fields["apps"])
        assertTrue(meter.pendingUploads(now).isEmpty())
        now += 5 * 60_000
        assertFalse(engine.usageDue(now))
        now += 10 * 60_000
        assertTrue(engine.usageDue(now))
    }

    @Test fun appliesEachCommandOnceAndAcksIt() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(
            command("c1", "add_block", extra = domain("reddit.com")),
            command("c2", "blocking_on", devices = listOf("mac")),
            command("c3", "remove_block", extra = domain("reddit.com")),
            command("c4", "blocking_on", createdAt = 10_000_500),
        )
        val engine = SyncEngine(api, MemoryState(), "0.2.0") { wall0 }
        run(engine, target)
        assertEquals(listOf("domain reddit.com", "on"), target.calls)
        assertEquals(mapOf("c1" to "applied", "c3" to "ignored", "c4" to "applied"), api.acks)
        assertEquals(10_000_500L, engine.state.cursor)
        run(engine, target)
        assertEquals(listOf("domain reddit.com", "on"), target.calls)
        assertEquals(10_000_500L - 3_600_000L, api.queries.last())
    }

    @Test fun aRefusedTargetIsAckedIgnored() {
        val api = FakeApi()
        val target = FakeTarget().apply { appResult = false }
        api.docs = listOf(command("c1", "add_block", extra = mapOf("target" to FsValue.MapV(mapOf("kind" to FsValue.Str("app"), "value" to FsValue.Str("com.instagram.android"))))))
        run(SyncEngine(api, MemoryState(), "0.2.0") { wall0 }, target)
        assertEquals(mapOf("c1" to "ignored"), api.acks)
    }

    @Test fun deletedCommandsChangeNothing() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(command("c1", "add_block", extra = domain("reddit.com")))
        val engine = SyncEngine(api, MemoryState(), "0.2.0") { wall0 }
        run(engine, target)
        api.docs = emptyList()
        run(engine, target)
        assertEquals(listOf("domain reddit.com"), target.calls)
        assertEquals(1, api.acks.size)
        assertNull(engine.state.lastError)
    }

    @Test fun anAlreadyAckedCommandIsNotRetried() {
        val api = FakeApi().apply { ackStatus = 403 }
        val target = FakeTarget()
        api.docs = listOf(command("c1", "blocking_on"))
        val engine = SyncEngine(api, MemoryState(), "0.2.0") { wall0 }
        run(engine, target)
        assertEquals(listOf("c1"), engine.state.seen)
        run(engine, target)
        assertEquals(listOf("on"), target.calls)
    }

    @Test fun offlineKeepsStateForNextTime() {
        val api = FakeApi().apply { offline = true }
        val target = FakeTarget()
        api.docs = listOf(command("c1", "blocking_on"))
        val store = MemoryState()
        val engine = SyncEngine(api, store, "0.2.0") { wall0 }
        try {
            run(engine, target)
            fail("expected offline")
        } catch (e: IOException) {
            engine.fail("Offline: ${e.message}")
        }
        assertEquals("Offline: offline", store.state.lastError)
        assertTrue(target.calls.isEmpty())
        api.offline = false
        run(engine, target)
        assertNull(engine.state.lastError)
        assertEquals(listOf("on"), target.calls)
    }

    @Test fun unsafeCommandIdsAreSkipped() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(command("../../devices/mac", "blocking_on"))
        run(SyncEngine(api, MemoryState(), "0.2.0") { wall0 }, target)
        assertTrue(target.calls.isEmpty())
        assertTrue(api.acks.isEmpty())
    }
}
