package today.siteblock.android.sync

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import today.siteblock.android.data.BlockListRepository
import today.siteblock.android.data.JsonFile
import today.siteblock.core.sync.DeviceAuth
import today.siteblock.core.sync.FirestoreClient
import today.siteblock.core.sync.SyncConfig
import today.siteblock.core.sync.SyncEngine
import today.siteblock.core.sync.SyncException
import today.siteblock.core.sync.SyncState
import today.siteblock.core.sync.SyncStateStore

/** What the "nell sync" screen shows. Never holds the password. */
data class SyncStatus(
    val config: SyncConfig = SyncConfig(),
    val signedIn: Boolean = false,
    val lastSyncAt: Long? = null,
    val lastError: String? = null,
    val busy: Boolean = false,
)

/**
 * nell sync on the phone. Every 5 minutes (and after sign-in or when the app opens) it applies nell's commands, sends
 * the heartbeat and uploads usage when due (a failed upload never stops commands). Network on Dispatchers.IO; the repository only on the main thread. Commands reach the
 * block list only through the repository's strengthen-only target.
 */
class SyncRunner(context: Context, private val repository: BlockListRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val configFile = JsonFile(File(context.filesDir, "sync-config.json"))
    private val stateFile = JsonFile(File(context.filesDir, "sync-state.json"))
    private val tokens = KeystoreTokenStore(File(context.filesDir, "sync-token.bin"))
    private val http = UrlConnectionTransport()
    private val appVersion: String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "dev"
    private var auth: DeviceAuth? = null
    private var engine: SyncEngine? = null

    /**
     * A sync-state.json that can't be read loads as no history. That never replays what was handled: the engine skips
     * every command this phone already acked and refuses blocks older than SyncEngine.STALE_MS.
     */
    private val stateStore = object : SyncStateStore {
        override fun load(): SyncState = try {
            stateFile.read()?.let { json.decodeFromString(SyncState.serializer(), it) } ?: SyncState()
        } catch (e: Exception) {
            SyncState()
        }

        override fun save(state: SyncState) {
            try {
                stateFile.write(json.encodeToString(SyncState.serializer(), state))
            } catch (e: IOException) {
                // The next pass saves again; until then the acks on the server keep handled commands from re-applying.
            }
        }
    }

    private val _status = MutableStateFlow(SyncStatus(config = loadConfig()))
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    fun start() {
        rebuild()
        scope.launch {
            while (isActive) {
                syncNow()
                delay(INTERVAL_MS)
            }
        }
    }

    /** A pass soon, without waiting (app opened). */
    fun syncSoon() {
        scope.launch { syncNow() }
    }

    /**
     * Saves the settings (a different project signs out first), signs in, then syncs. The sync state only moves to the
     * new project once that first pass runs after a successful sign-in (each project keeps its own handled commands, so
     * switching back replays nothing); a failed sign-in leaves it as it was. Usage counting starts at a successful
     * sign-in, from an empty ledger. The password is never stored.
     */
    suspend fun signIn(projectId: String, apiKey: String, password: String) {
        val next = SyncConfig(projectId.trim(), apiKey.trim())
        if (next != _status.value.config) {
            withContext(Dispatchers.IO) {
                tokens.save(null)
                try {
                    configFile.write(json.encodeToString(SyncConfig.serializer(), next))
                } catch (e: IOException) {
                    // Kept in memory for this run; the user can save again.
                }
            }
            _status.value = _status.value.copy(config = next, signedIn = false)
            rebuild()
        }
        val auth = auth ?: run {
            _status.value = _status.value.copy(lastError = "Enter a valid Firebase project id and Web API key.")
            return
        }
        _status.value = _status.value.copy(busy = true, lastError = null)
        val error = withContext(Dispatchers.IO) {
            try {
                auth.signIn(password)
                null
            } catch (e: SyncException) {
                e.message
            } catch (e: IOException) {
                "Offline: ${e.message}"
            } catch (e: GeneralSecurityException) {
                "Couldn't store the sign-in securely: ${e.message}"
            } catch (e: ProviderException) {
                "Couldn't store the sign-in securely: ${e.message}"
            }
        }
        _status.value = _status.value.copy(busy = false, signedIn = error == null, lastError = error)
        if (error == null) {
            repository.startUsage()
            syncNow(forceUsage = true)
        }
    }

    /** Signs out, stops usage counting and deletes the usage not yet sent. */
    fun signOut() {
        scope.launch {
            withContext(Dispatchers.IO) { auth?.signOut() ?: tokens.save(null) }
            repository.followSyncSignIn(false)
            _status.value = _status.value.copy(signedIn = false)
        }
    }

    suspend fun syncNow(forceUsage: Boolean = false) {
        mutex.withLock {
            val engine = engine
            val auth = auth
            if (engine == null || auth == null) {
                repository.followSyncSignIn(false)
                return
            }
            if (!withContext(Dispatchers.IO) { auth.isSignedIn }) {
                repository.followSyncSignIn(false)
                _status.value = _status.value.copy(signedIn = false)
                return
            }
            // Signed in by an older version: counting starts now (never from before).
            repository.followSyncSignIn(true)
            // Another project than the saved state's: its usage is new, so every kept hour goes up again.
            if (engine.projectChanged) repository.forgetUsageUploads()
            _status.value = _status.value.copy(busy = true, signedIn = true)
            try {
                val uploads = if (forceUsage || engine.usageDue()) repository.pendingUsageUploads() else null
                val pulled = withContext(Dispatchers.IO) { engine.pull(uploads) }
                repository.markUsageUploaded(pulled.uploaded)
                // Applies the commands, then re-anchors focus windows against the server's time (ends only move later).
                val outcomes = SyncEngine.applyAll(pulled.commands, repository.remoteTarget, pulled.serverNowMs)
                withContext(Dispatchers.IO) { engine.finish(outcomes, pulled.usageError) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = if (e is IOException) "Offline: ${e.message}" else e.message ?: "Sync failed"
                withContext(Dispatchers.IO) { engine.fail(message) }
            }
            val signedIn = withContext(Dispatchers.IO) { auth.isSignedIn }
            repository.followSyncSignIn(signedIn)
            _status.value = _status.value.copy(
                busy = false,
                signedIn = signedIn,
                lastSyncAt = engine.state.lastSyncAt,
                lastError = engine.state.lastError,
            )
        }
    }

    private fun rebuild() {
        val config = _status.value.config
        if (!config.isComplete) {
            auth = null
            engine = null
            return
        }
        val auth = DeviceAuth(config, http, tokens) { System.currentTimeMillis() }
        val client = FirestoreClient(config.projectId, http, { auth.idToken() }, { auth.invalidate() })
        // The wall clock only paces usage uploads; focus windows are checked against the server's time.
        val engine = SyncEngine(client, stateStore, appVersion, config.projectId) { System.currentTimeMillis() }
        this.auth = auth
        this.engine = engine
        _status.value = _status.value.copy(lastSyncAt = engine.state.lastSyncAt, lastError = engine.state.lastError)
    }

    private fun loadConfig(): SyncConfig = try {
        configFile.read()?.let { json.decodeFromString(SyncConfig.serializer(), it) } ?: SyncConfig()
    } catch (e: Exception) {
        SyncConfig()
    }

    companion object {
        const val INTERVAL_MS = 5 * 60_000L
    }
}
