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
    /** An hour before [wall0]: recent enough to apply with no sync history (see SyncEngine.STALE_MS). */
    private val recent = wall0 - 3_600_000L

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

        /** The server's time on every reply (null = the reply doesn't say). */
        var serverTime: Long? = null

        /** Like Firestore: createdAt >= since, ordered by (createdAt, id), strictly after the cursor, cut at the limit. */
        override fun commands(sinceCreatedAt: Long, after: CommandCursor?, limit: Int): CommandPage {
            if (offline) throw IOException("offline")
            if (after == null) queries += sinceCreatedAt
            fun key(d: FsDocument) = (d.fields["createdAt"]?.asLong ?: 0) to d.id
            val afterKey = after?.let { (it.createdAt.asLong ?: 0) to it.id }
            val page = docs.filter { (it.fields["createdAt"]?.asLong ?: 0) >= sinceCreatedAt }
                .sortedWith(compareBy<FsDocument>({ key(it).first }, { key(it).second }))
                .filter { d -> afterKey == null || compareValuesBy(key(d), afterKey, { it.first }, { it.second }) > 0 }
                .take(limit)
            return CommandPage(page, serverTime)
        }

        val acks: Map<String, String?>
            get() = writes.flatten().filter { it.mustNotExist }.associate { it.path.substringAfterLast('/') to it.fields["result"]?.asString }

        override fun ackedIds(ids: List<String>): Set<String> {
            if (offline) throw IOException("offline")
            return acks.keys.intersect(ids.toSet())
        }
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

    private fun command(id: String, type: String, devices: List<String> = listOf("mac", "android"), createdAt: Long = recent, extra: Map<String, FsValue> = emptyMap()) =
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
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { now }
        val meter = UsageMeter().apply { startCollecting(wall0) }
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
            command("c4", "blocking_on", createdAt = recent + 500),
        )
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 }
        run(engine, target)
        assertEquals(listOf("domain reddit.com", "on"), target.calls)
        assertEquals(mapOf("c1" to "applied", "c3" to "ignored", "c4" to "applied"), api.acks)
        assertEquals(recent + 500, engine.state.cursor)
        run(engine, target)
        assertEquals(listOf("domain reddit.com", "on"), target.calls)
        assertEquals(recent + 500 - 3_600_000L, api.queries.last())
    }

    @Test fun aRefusedTargetIsAckedIgnored() {
        val api = FakeApi()
        val target = FakeTarget().apply { appResult = false }
        api.docs = listOf(command("c1", "add_block", extra = mapOf("target" to FsValue.MapV(mapOf("kind" to FsValue.Str("app"), "value" to FsValue.Str("com.instagram.android"))))))
        run(SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 }, target)
        assertEquals(mapOf("c1" to "ignored"), api.acks)
    }

    @Test fun deletedCommandsChangeNothing() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(command("c1", "add_block", extra = domain("reddit.com")))
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 }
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
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 }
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
        val engine = SyncEngine(api, store, "0.2.0", "nell-test") { wall0 }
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

    @Test fun pagesPast200CommandsInOneHour() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = (0 until 250).map { i -> command("c$i", "blocking_on", createdAt = wall0 + i * 1000L) } +
            command("late", "blocking_on", createdAt = wall0 + 10 * 3_600_000L)
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 + 11 * 3_600_000L }
        run(engine, target)
        assertEquals(251, api.acks.size)
        assertTrue("c249" in api.acks && "late" in api.acks)
        run(engine, target)
        assertEquals(251, target.calls.size)
    }

    @Test fun aFarFutureCommandDoesNotHideLaterOnes() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(
            command("now", "add_block", createdAt = wall0, extra = domain("a.com")),
            command("future", "add_block", createdAt = wall0 + 365 * 86_400_000L, extra = domain("b.com")),
        )
        var now = wall0 + 60_000
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { now }
        run(engine, target, now = now)
        // Still applied (it is valid), but the cursor doesn't move past now.
        assertEquals(listOf("domain a.com", "domain b.com"), target.calls)
        assertTrue(engine.state.cursor <= now)
        now += 5 * 60_000
        api.docs = api.docs + command("next", "add_block", createdAt = wall0 + 2 * 60_000, extra = domain("c.com"))
        run(engine, target, now = now)
        assertEquals(listOf("domain a.com", "domain b.com", "domain c.com"), target.calls)
    }

    @Test fun focusWindowsAreCheckedAgainstTheServersClockNotThePhones() {
        val api = FakeApi().apply { serverTime = wall0 }
        val target = FakeTarget()
        val focus = mapOf(
            "startsAt" to FsValue.Int64(wall0), "endsAt" to FsValue.Int64(wall0 + 4 * 3_600_000L), "approvedProposalId" to FsValue.Str("p"),
            "targets" to FsValue.Arr(listOf(FsValue.MapV(mapOf("kind" to FsValue.Str("domain"), "value" to FsValue.Str("x.com"))))),
        )
        api.docs = listOf(command("f1", "focus_window", createdAt = wall0, extra = focus))
        // The phone's clock is 5 hours fast, past the window's end.
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 + 5 * 3_600_000L }
        val pulled = engine.pull(null)
        val spec = ((pulled.commands.single().decision as CommandDecision.Apply).command as RemoteCommand.StartFocus).spec
        assertEquals(wall0, spec.serverNowMs)
        engine.finish(SyncEngine.applyAll(pulled.commands, target))
        assertEquals(listOf("focus f1"), target.calls)
        assertEquals(mapOf("f1" to "applied"), api.acks)
    }

    @Test fun aFutureCreatedAtIsClampedToTheServersTimeNotThePhones() {
        val api = FakeApi().apply { serverTime = wall0 }
        api.docs = listOf(command("c1", "blocking_on", createdAt = wall0 + 2 * 3_600_000L))
        // The phone's clock is 5 hours fast: it must not let the cursor run ahead of the server.
        val engine = SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 + 5 * 3_600_000L }
        run(engine, FakeTarget())
        assertEquals(wall0, engine.state.cursor)
    }

    @Test fun switchingFirebaseProjectStartsAfreshOnceAPassRunsAndParksTheOldOne() {
        val old = SyncState(projectId = "nell-old", cursor = wall0, seen = listOf("c1"), lastSyncAt = wall0, lastUsageUploadAt = wall0)
        val store = MemoryState().apply { state = old }
        val engine = SyncEngine(FakeApi(), store, "0.2.0", "nell-new") { wall0 }
        assertTrue(engine.projectChanged)
        val parked = mapOf("nell-old" to ProjectMark(cursor = wall0, seen = listOf("c1")))
        assertEquals(SyncState(projectId = "nell-new", otherProjects = parked), engine.state)
        assertTrue(engine.usageDue(wall0))
        // Nothing is saved until a pass runs (after a successful sign-in).
        assertEquals(old, store.state)
        run(engine, FakeTarget())
        assertFalse(engine.projectChanged)
        assertEquals("nell-new", store.state.projectId)
        assertEquals(parked, store.state.otherProjects)
        // The same project keeps its state; an older state without a project is adopted.
        assertFalse(SyncEngine(FakeApi(), store, "0.2.0", "nell-new") { wall0 }.projectChanged)
        val older = MemoryState().apply { state = SyncState(cursor = wall0, seen = listOf("c1")) }
        val adopted = SyncEngine(FakeApi(), older, "0.2.0", "nell-new") { wall0 }
        assertFalse(adopted.projectChanged)
        assertEquals(SyncState(projectId = "nell-new", cursor = wall0, seen = listOf("c1")), adopted.state)
    }

    @Test fun unsafeCommandIdsAreSkipped() {
        val api = FakeApi()
        val target = FakeTarget()
        api.docs = listOf(command("../../devices/mac", "blocking_on"))
        run(SyncEngine(api, MemoryState(), "0.2.0", "nell-test") { wall0 }, target)
        assertTrue(target.calls.isEmpty())
        assertTrue(api.acks.isEmpty())
    }
}
