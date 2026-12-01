package today.siteblock.core.sync

import java.io.IOException
import kotlinx.serialization.Serializable
import today.siteblock.core.usage.UsageUpload

/** An ack still to send for a command already handled on this phone. */
@Serializable
data class PendingAck(val id: String, val result: String)

/** What the engine keeps for a Firebase project it isn't signed in to right now. */
@Serializable
data class ProjectMark(
    val cursor: Long = 0,
    val seen: List<String> = emptyList(),
    val pendingAcks: List<PendingAck> = emptyList(),
)

/**
 * What the engine remembers between runs (sync-state.json). A command is handled (and saved) once it is applied, before
 * its ack goes out, so it never applies twice. If the file is lost, commands this phone already acked are still skipped
 * (the engine reads its acks before applying anything), and blocks older than [SyncEngine.STALE_MS] are refused.
 */
@Serializable
data class SyncState(
    /** The Firebase project this state belongs to ("" = older state, adopted by the next engine). */
    val projectId: String = "",
    /** Highest createdAt handled (never past the server's time); the next query starts an hour before it. */
    val cursor: Long = 0,
    /** Ids already handled (the last 1000). */
    val seen: List<String> = emptyList(),
    /** Acks that failed to go out; retried at the start of every pass. */
    val pendingAcks: List<PendingAck> = emptyList(),
    val lastSyncAt: Long? = null,
    val lastUsageUploadAt: Long? = null,
    val lastError: String? = null,
    /** The handled ids of other projects (the last [SyncEngine.MAX_OTHER_PROJECTS]), so switching back replays nothing. */
    val otherProjects: Map<String, ProjectMark> = emptyMap(),
) {
    /** This state moved to [project]: the current project is parked and [project]'s own marks (if any) come back. */
    fun switchedTo(project: String): SyncState {
        val parked = (otherProjects - project - projectId) + (projectId to ProjectMark(cursor, seen, pendingAcks))
        val back = otherProjects[project] ?: ProjectMark()
        return SyncState(
            projectId = project,
            cursor = back.cursor,
            seen = back.seen,
            pendingAcks = back.pendingAcks,
            otherProjects = parked.entries.toList().takeLast(SyncEngine.MAX_OTHER_PROJECTS).associate { it.key to it.value },
        )
    }
}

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
 *
 * A command never applies twice, so a replay can't undo what Jesse ended or removed through the gate: it is marked
 * handled and saved before its ack goes out (a failed ack is queued and retried), commands this phone already acked are
 * skipped, each project keeps its own handled ids, and with no sync history old blocks are refused.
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

    /**
     * True while the saved state belongs to another Firebase project. Building the engine saves nothing: the switch is
     * saved by the first pass (which needs a sign-in), so a sign-in that fails leaves sync-state.json as it was. Usage
     * needs nothing here: the sign-in that switches project starts a fresh usage ledger.
     */
    @Volatile
    var projectChanged: Boolean
        private set

    /** Why queued acks didn't go out this pass (kept as the pass's error unless usage failed too). */
    private var ackError: String? = null

    init {
        val loaded = store.load()
        projectChanged = loaded.projectId.isNotEmpty() && loaded.projectId != projectId
        state = if (projectChanged) loaded.switchedTo(projectId) else loaded.copy(projectId = projectId)
    }

    /** Usage is due every 15 minutes by the wall clock, and right away if the clock now reads before the last upload. */
    fun usageDue(now: Long = clock()): Boolean =
        state.lastUsageUploadAt?.let { now < it || now - it >= USAGE_INTERVAL_MS } ?: true

    /**
     * Sends the acks queued by earlier passes, then every unseen command, parsed against the server's time, then the
     * heartbeat (every pass) and usage (when [uploads] isn't null). Pages by (createdAt, id) until a page comes back
     * short, so any number of commands in the overlap hour is read. Before a page is handed out, the commands this phone
     * already acked become [CommandDecision.AlreadyAcked] (handled without applying), and, with no sync history, blocks older than [STALE_MS] become
     * "ignored". A failed heartbeat, usage upload or queued ack never stops commands: it is reported in
     * [PullResult.usageError] (usage) or kept as the pass's error (acks), and retried next pass.
     */
    fun pull(uploads: List<UsageUpload>?): PullResult {
        val now = clock()
        ackError = null
        val noHistory = state.cursor == 0L && state.seen.isEmpty()
        sendPendingAcks()
        val seen = state.seen.toHashSet()
        val since = maxOf(0L, state.cursor - OVERLAP_MS)
        val commands = mutableListOf<PendingCommand>()
        var after: CommandCursor? = null
        var serverNow: Long? = null
        var pages = 0
        while (pages++ < MAX_PAGES) {
            val page = api.commands(since, after, PAGE_SIZE)
            serverNow = page.serverTimeMs ?: serverNow
            val reference = serverNow ?: now
            val parsed = page.docs.filter { SAFE_ID.matches(it.id) && seen.add(it.id) }
                .map { CommandParser.parse(it.id, it.fields, serverNow) }
            val mine = parsed.filter { it.decision != CommandDecision.NotForThisDevice }.map { it.id }
            val acked = if (mine.isEmpty()) emptySet() else api.ackedIds(mine)
            for (p in parsed) {
                val decision = when {
                    p.id in acked -> CommandDecision.AlreadyAcked
                    noHistory && isStale(p, reference) -> CommandDecision.Ignore(STALE_REASON)
                    else -> p.decision
                }
                commands += PendingCommand(p.id, p.createdAt, decision, cursorAt(p.createdAt, reference))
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
     * Marks every handled command (cursor, seen ids, queued ack) and saves that first, then sends the acks. A failed
     * ack stays queued for the next pass; the command never applies again. [usageError] (from [PullResult]) is kept as
     * the pass's error, so a failing upload shows even though commands went through.
     */
    fun finish(outcomes: List<CommandOutcome>, usageError: String? = null) {
        for (o in outcomes) markHandled(o.id, o.cursorAt, o.applied?.let { PendingAck(o.id, if (it) "applied" else "ignored") })
        save()
        sendPendingAcks()
        state = state.copy(lastSyncAt = clock(), lastError = (usageError ?: ackError)?.take(300))
        save()
    }

    /** Records a failed pass (whatever was handled before the failure is kept). */
    fun fail(message: String) {
        state = state.copy(lastError = message.take(300))
        save()
    }

    private fun save() {
        store.save(state)
        projectChanged = false
    }

    private fun markHandled(id: String, cursorAt: Long, ack: PendingAck?) {
        state = state.copy(
            cursor = maxOf(state.cursor, cursorAt),
            seen = (state.seen + id).takeLast(MAX_SEEN),
            pendingAcks = if (ack == null) state.pendingAcks else (state.pendingAcks.filterNot { it.id == id } + ack).takeLast(MAX_SEEN),
        )
    }

    /**
     * Sends the queued acks in order. A 403 or 409 means the ack already exists or the command was deleted: done. Any
     * other failure stops here (most likely offline) and leaves the rest queued.
     */
    private fun sendPendingAcks() {
        for (ack in state.pendingAcks.toList()) {
            try {
                api.commit(
                    listOf(FsWrite("devices/${CommandParser.DEVICE_ID}/acks/${ack.id}", mapOf("result" to FsValue.Str(ack.result)), serverTimeField = "appliedAt", mustNotExist = true)),
                )
            } catch (e: SyncException) {
                if (e.status != 403 && e.status != 409) {
                    ackError = "Ack failed (retried next pass): ${e.message}"
                    return
                }
            } catch (e: IOException) {
                ackError = "Ack failed (offline, retried next pass): ${e.message}"
                return
            }
            state = state.copy(pendingAcks = state.pendingAcks.filterNot { it.id == ack.id })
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
        /** With no sync history (first sync, or sync-state.json lost), blocks older than this are refused. */
        const val STALE_MS = 7 * 86_400_000L
        const val STALE_REASON = "older than 7 days and this phone has no sync history"
        /** How many other Firebase projects' handled ids are kept. */
        const val MAX_OTHER_PROJECTS = 4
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

        /** An add_block or blocking_on created more than [STALE_MS] before [reference] (focus windows expire by themselves). */
        fun isStale(p: ParsedCommand, reference: Long): Boolean {
            val command = (p.decision as? CommandDecision.Apply)?.command ?: return false
            return command !is RemoteCommand.StartFocus && p.createdAt < reference - STALE_MS
        }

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
                    CommandDecision.NotForThisDevice, CommandDecision.AlreadyAcked -> CommandOutcome(c.id, c.cursorAt, null)
                }
            }
            if (serverNowMs != null) target.remoteReanchorFocus(serverNowMs)
            return outcomes
        }
    }
}
