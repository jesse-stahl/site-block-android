package today.siteblock.core.sync

import kotlinx.serialization.Serializable
import today.siteblock.core.usage.UsageUpload

/** What the engine remembers between runs (sync-state.json). Losing it is harmless: commands re-apply idempotently. */
@Serializable
data class SyncState(
    /** Highest createdAt handled; the next query starts an hour before it. */
    val cursor: Long = 0,
    /** Ids already handled (the last 1000). */
    val seen: List<String> = emptyList(),
    val lastSyncAt: Long? = null,
    val lastUsageUploadAt: Long? = null,
    val lastError: String? = null,
)

interface SyncStateStore {
    fun load(): SyncState
    fun save(state: SyncState)
}

data class PendingCommand(val id: String, val createdAt: Long, val decision: CommandDecision)

data class PullResult(val uploaded: List<UsageUpload>, val commands: List<PendingCommand>)

/** [applied]: null = not for this phone (no ack), true/false = ack "applied"/"ignored". */
data class CommandOutcome(val id: String, val createdAt: Long, val applied: Boolean?)

/**
 * One sync pass, split so the app keeps its repository on the main thread: [pull] and [finish] do network I/O
 * (call them on Dispatchers.IO); [applyAll] applies commands through the strengthen-only target (main thread).
 * Nothing synced can weaken blocking: commands only reach the phone through StrengthenOnlyTarget.
 */
class SyncEngine(
    private val api: FirestoreApi,
    private val store: SyncStateStore,
    private val appVersion: String,
    private val clock: () -> Long,
) {
    @Volatile
    var state: SyncState = store.load()
        private set

    fun usageDue(now: Long = clock()): Boolean = state.lastUsageUploadAt?.let { now - it >= USAGE_INTERVAL_MS } ?: true

    /** Heartbeat and usage (when [uploads] isn't null), then the unseen commands, parsed. */
    fun pull(uploads: List<UsageUpload>?): PullResult {
        val now = clock()
        val sent = mutableListOf<UsageUpload>()
        if (uploads != null) {
            api.commit(listOf(heartbeat()))
            for (chunk in uploads.chunked(USAGE_BATCH)) {
                api.commit(chunk.map { usageWrite(it) })
                sent += chunk
            }
            state = state.copy(lastUsageUploadAt = now)
        }
        val seen = state.seen.toHashSet()
        val docs = api.commands(maxOf(0L, state.cursor - OVERLAP_MS), PAGE_SIZE)
        val commands = docs.filter { it.id !in seen && SAFE_ID.matches(it.id) }.map { doc ->
            val parsed = CommandParser.parse(doc.id, doc.fields, now)
            PendingCommand(doc.id, parsed.createdAt, parsed.decision)
        }
        return PullResult(sent, commands)
    }

    /** Acks what was applied or ignored, remembers every handled id, and saves. */
    fun finish(outcomes: List<CommandOutcome>) {
        for (o in outcomes) {
            o.applied?.let { ack(o.id, if (it) "applied" else "ignored") }
            state = state.copy(cursor = maxOf(state.cursor, o.createdAt), seen = (state.seen + o.id).takeLast(MAX_SEEN))
        }
        state = state.copy(lastSyncAt = clock(), lastError = null)
        store.save(state)
    }

    /** Records a failed pass (whatever was handled before the failure is kept). */
    fun fail(message: String) {
        state = state.copy(lastError = message.take(300))
        store.save(state)
    }

    private fun ack(id: String, result: String) {
        try {
            api.commit(
                listOf(FsWrite("devices/${CommandParser.DEVICE_ID}/acks/$id", mapOf("result" to FsValue.Str(result)), serverTimeField = "appliedAt", mustNotExist = true)),
            )
        } catch (e: SyncException) {
            // 403/409: already acknowledged, or the command was deleted. Nothing to retry.
            if (e.status != 403 && e.status != 409) throw e
        }
    }

    private fun heartbeat() = FsWrite(
        "devices/${CommandParser.DEVICE_ID}",
        mapOf("kind" to FsValue.Str(CommandParser.DEVICE_ID), "appVersion" to FsValue.Str(appVersion.take(40))),
        serverTimeField = "lastSeenAt",
    )

    companion object {
        const val OVERLAP_MS = 3_600_000L
        const val MAX_SEEN = 1000
        const val PAGE_SIZE = 200
        const val USAGE_BATCH = 20
        const val USAGE_INTERVAL_MS = 15 * 60_000L
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /** Exactly the fields the rules allow: hour, apps, domains (+ server-time submittedAt). */
        fun usageWrite(u: UsageUpload) = FsWrite(
            "devices/${CommandParser.DEVICE_ID}/usage/${u.hour}",
            mapOf(
                "hour" to FsValue.Str(u.hour),
                "apps" to FsValue.MapV(u.apps.mapValues { FsValue.Int64(it.value.toLong()) }),
                "domains" to FsValue.MapV(u.domains.mapValues { FsValue.Int64(it.value.toLong()) }),
            ),
            serverTimeField = "submittedAt",
        )

        /** Main thread: applies each command through the strengthen-only target. */
        fun applyAll(commands: List<PendingCommand>, target: StrengthenOnlyTarget): List<CommandOutcome> = commands.map { c ->
            when (val d = c.decision) {
                is CommandDecision.Apply -> CommandOutcome(c.id, c.createdAt, RemoteApplier.apply(d.command, target))
                is CommandDecision.Ignore -> CommandOutcome(c.id, c.createdAt, false)
                CommandDecision.NotForThisDevice -> CommandOutcome(c.id, c.createdAt, null)
            }
        }
    }
}
