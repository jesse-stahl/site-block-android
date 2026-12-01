package today.siteblock.core.sync

import java.io.IOException
import kotlinx.serialization.Serializable
import today.siteblock.core.usage.UsageUpload

/** What the engine remembers between runs (sync-state.json). Losing it is harmless: commands re-apply idempotently. */
@Serializable
data class SyncState(
    /** The Firebase project this state belongs to ("" = older state, adopted by the next engine). */
    val projectId: String = "",
    /** Highest createdAt handled (never past the server's time); the next query starts an hour before it. */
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

/**
 * [cursorAt] is where handling this command may move the cursor: its createdAt, except that a createdAt more than
 * [SyncEngine.FUTURE_SLACK_MS] past the server's time is quarantined at the server's time.
 */
data class PendingCommand(val id: String, val createdAt: Long, val decision: CommandDecision, val cursorAt: Long = createdAt)

/**
 * [serverNowMs]: the server's time from the last command page (null if no reply carried one). [usageError]: why the
 * heartbeat or usage upload failed this pass (commands were still fetched); null if it went up.
 */
data class PullResult(
    val uploaded: List<UsageUpload>,
    val commands: List<PendingCommand>,
    val serverNowMs: Long? = null,
    val usageError: String? = null,
)

/** [applied]: null = not for this phone (no ack), true/false = ack "applied"/"ignored". */
data class CommandOutcome(val id: String, val cursorAt: Long, val applied: Boolean?)

/**
 * One sync pass, split so the app keeps its repository on the main thread: [pull] and [finish] do network I/O
 * (call them on Dispatchers.IO); [applyAll] applies commands through the strengthen-only target (main thread).
 * Nothing synced can weaken blocking: commands only reach the phone through StrengthenOnlyTarget. [clock] (the phone's
 * wall clock) only paces usage uploads (a clock set back makes usage due, never stops it) and stands in for the
 * server's time when a reply doesn't carry one.
 */
class SyncEngine(
    private val api: FirestoreApi,
    private val store: SyncStateStore,
    private val appVersion: String,
    private val projectId: String,
    private val clock: () -> Long,
) {
    @Volatile
    var state: SyncState
        private set

    /** True if the saved state belonged to another Firebase project and was reset (the caller resets usage marks). */
    val projectChanged: Boolean

    init {
        val loaded = store.load()
        projectChanged = loaded.projectId.isNotEmpty() && loaded.projectId != projectId
        state = if (projectChanged) SyncState(projectId = projectId) else loaded.copy(projectId = projectId)
        if (projectChanged) store.save(state)
    }

    /** Usage is due every 15 minutes by the wall clock, and right away if the clock now reads before the last upload. */
    fun usageDue(now: Long = clock()): Boolean =
        state.lastUsageUploadAt?.let { now < it || now - it >= USAGE_INTERVAL_MS } ?: true

    /**
     * Every unseen command first, parsed against the server's time, then the heartbeat (every pass) and usage (when
     * [uploads] isn't null). Pages by (createdAt, id) until a page comes back short, so any number of commands in the
     * overlap hour is read. A failed heartbeat or usage upload never stops commands: it is reported in
     * [PullResult.usageError] and the usage stays due for the next pass.
     */
    fun pull(uploads: List<UsageUpload>?): PullResult {
        val now = clock()
        val seen = state.seen.toHashSet()
        val since = maxOf(0L, state.cursor - OVERLAP_MS)
        val commands = mutableListOf<PendingCommand>()
        var after: CommandCursor? = null
        var serverNow: Long? = null
        var pages = 0
        while (pages++ < MAX_PAGES) {
            val page = api.commands(since, after, PAGE_SIZE)
            serverNow = page.serverTimeMs ?: serverNow
            for (doc in page.docs) {
                if (!seen.add(doc.id) || !SAFE_ID.matches(doc.id)) continue
                val parsed = CommandParser.parse(doc.id, doc.fields, serverNow)
                commands += PendingCommand(doc.id, parsed.createdAt, parsed.decision, cursorAt(parsed.createdAt, serverNow ?: now))
            }
            if (page.docs.size < PAGE_SIZE) break
            val last = page.docs.last()
            after = CommandCursor(last.fields["createdAt"] ?: FsValue.Int64(0), last.id)
        }
        val sent = mutableListOf<UsageUpload>()
        val usageError = try {
            api.commit(listOf(heartbeat()))
            if (uploads != null) {
                for (chunk in uploads.chunked(USAGE_BATCH)) {
                    api.commit(chunk.map { usageWrite(it) })
                    sent += chunk
                }
                state = state.copy(lastUsageUploadAt = now)
            }
            null
        } catch (e: SyncException) {
            "Usage upload failed: ${e.message}"
        } catch (e: IOException) {
            "Usage upload failed (offline): ${e.message}"
        }
        return PullResult(sent, commands, serverNow, usageError)
    }

    /**
     * Acks what was applied or ignored, remembers every handled id, and saves. [usageError] (from [PullResult]) is kept
     * as the pass's error, so a failing upload shows even though commands went through.
     */
    fun finish(outcomes: List<CommandOutcome>, usageError: String? = null) {
        for (o in outcomes) {
            o.applied?.let { ack(o.id, if (it) "applied" else "ignored") }
            state = state.copy(cursor = maxOf(state.cursor, o.cursorAt), seen = (state.seen + o.id).takeLast(MAX_SEEN))
        }
        state = state.copy(lastSyncAt = clock(), lastError = usageError?.take(300))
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
        /** A pass reads at most this many pages (10 000 commands); the rest waits for the next pass. */
        const val MAX_PAGES = 50
        /** A createdAt further than this past the server's time is quarantined: applied, but the cursor stays at now. */
        const val FUTURE_SLACK_MS = 10 * 60_000L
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

        fun cursorAt(createdAt: Long, serverNow: Long): Long = if (createdAt > serverNow + FUTURE_SLACK_MS) serverNow else createdAt

        /**
         * Main thread: applies each command through the strengthen-only target, then (with the server's time) re-anchors
         * the listed focus windows, which can only move their ends later.
         */
        fun applyAll(commands: List<PendingCommand>, target: StrengthenOnlyTarget, serverNowMs: Long? = null): List<CommandOutcome> {
            val outcomes = commands.map { c ->
                when (val d = c.decision) {
                    is CommandDecision.Apply -> CommandOutcome(c.id, c.cursorAt, RemoteApplier.apply(d.command, target))
                    is CommandDecision.Ignore -> CommandOutcome(c.id, c.cursorAt, false)
                    CommandDecision.NotForThisDevice -> CommandOutcome(c.id, c.cursorAt, null)
                }
            }
            if (serverNowMs != null) target.remoteReanchorFocus(serverNowMs)
            return outcomes
        }
    }
}
