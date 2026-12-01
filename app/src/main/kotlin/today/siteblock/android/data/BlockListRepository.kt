package today.siteblock.android.data

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import today.siteblock.android.system.PrivateDnsCheck
import today.siteblock.android.system.ServiceNames
import today.siteblock.android.system.SystemApps
import today.siteblock.core.AttemptCoalescer
import today.siteblock.core.AttemptLog
import today.siteblock.core.BlockList
import today.siteblock.core.BlockListCodec
import today.siteblock.core.CatalogEntry
import today.siteblock.core.Enforcement
import today.siteblock.core.EnforcementPolicy
import today.siteblock.core.GateController
import today.siteblock.core.GateStrengthenTarget
import today.siteblock.core.ItemSource
import today.siteblock.core.PauseDuration
import today.siteblock.core.PendingWeaken
import today.siteblock.core.sync.FocusWindowSpec
import today.siteblock.core.sync.StrengthenOnlyTarget
import today.siteblock.core.usage.UsageLedger
import today.siteblock.core.usage.UsageMeter
import today.siteblock.core.usage.UsageUpload

/**
 * Single owner of SiteBlock's state. MAIN-THREAD ONLY for every public method. Persists the
 * block list to filesDir/blocklist.json on every change (a listed focus window's running time at most once a minute,
 * and at shutdown: see GateController.tick), ticks the friction gate, publishes
 * [state] for the UI and [enforcement] for the services, and starts/stops the VPN service when
 * the web filter should switch on or off. [clock] is SystemClock.elapsedRealtime() (deep sleep included): every
 * blocking rule, focus windows included, runs on it. [wallClock] only stamps usage hours.
 */
class BlockListRepository(
    private val context: Context,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val listFile = JsonFile(File(context.filesDir, "blocklist.json"))
    private val attemptsFile = JsonFile(File(context.filesDir, "attempts.json"))
    private val usageFile = JsonFile(File(context.filesDir, "usage.json"))
    private val bootCount = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val coalescer = AttemptCoalescer()

    private var problem: String? = null
    private var runtime = RuntimeStatus()
    private var lastFilterActive: Boolean? = null
    private var attempts: AttemptLog = loadAttempts()
    private val controller = GateController(loadList(), bootCount) { save(it) }
    private val usage = UsageMeter(loadUsage())
    private var unsavedSamples = 0

    private val _enforcement = MutableStateFlow(controller.enforcement(clock()))
    /** What the services must enforce right now. Safe to read from any thread. */
    val enforcement: StateFlow<Enforcement> = _enforcement.asStateFlow()

    private val _state = MutableStateFlow(buildState(clock()))
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * What nell's synced commands may do: add, resume, turn on, schedule a focus window. There is no way from here
     * to remove, pause, turn off or end anything early, nor to block a system or home screen app. Main thread only.
     */
    val remoteTarget: StrengthenOnlyTarget = object : StrengthenOnlyTarget {
        private val gate = GateStrengthenTarget(controller, clock) { SystemApps.isProtected(context, it) }
        override fun remoteAddDomain(host: String): Boolean = actNow { gate.remoteAddDomain(host) }
        override fun remoteAddApp(packageId: String): Boolean = actNow { gate.remoteAddApp(packageId) }
        override fun remoteTurnOn(): Boolean = actNow { gate.remoteTurnOn() }
        override fun remoteAddFocusWindow(spec: FocusWindowSpec): Boolean = actNow { gate.remoteAddFocusWindow(spec) }
        override fun remoteReanchorFocus(serverNowMs: Long): Boolean = actNow { gate.remoteReanchorFocus(serverNowMs) }
    }

    /** Start ticking: every second while a gate is pending, otherwise every 15 s (or when poked). */
    fun start() {
        scope.launch {
            while (isActive) {
                publish()
                val waitMs = if (controller.pending != null) 1_000L else 15_000L
                withTimeoutOrNull(waitMs) { wake.receive() }
            }
        }
    }

    // ---- strengthen (instant) ----
    fun turnOn(): Boolean = act { controller.turnOn() }
    fun addDomain(raw: String): Boolean = act { controller.addDomain(raw) }
    fun addApp(packageId: String, label: String, source: ItemSource): Boolean = act { controller.addApp(packageId, label, source) }
    fun addBuiltin(entry: CatalogEntry): Boolean = act { controller.addBuiltin(entry) }
    fun resume(itemId: String): Boolean = act { controller.resume(itemId) }
    fun resumeFilter(): Boolean = act { controller.resumeFilter() }
    fun removeFromWhitelist(packageId: String): Boolean = act { controller.removeFromWhitelist(packageId) }

    // ---- only while off ----
    fun pause(itemId: String): Boolean = act { controller.pause(itemId) }
    fun setWaitMinutes(minutes: Int): Boolean = act { controller.setWaitMinutes(minutes) }
    fun setConfirmMinutes(minutes: Int): Boolean = act { controller.setConfirmMinutes(minutes) }

    // ---- weaken (gated) ----
    fun requestTurnOff(): Boolean = act { controller.requestTurnOff(clock()) }
    fun requestRemove(itemId: String): Boolean = act { controller.requestRemove(itemId, clock()) }
    fun requestPauseFilter(duration: PauseDuration): Boolean = act { controller.requestPauseFilter(duration, clock()) }
    fun requestWhitelist(packageId: String, label: String): Boolean = act { controller.requestWhitelist(packageId, label, clock()) }
    fun requestEndFocus(windowId: String): Boolean = act { controller.requestEndFocus(windowId, clock()) }
    fun cancelPending(): Boolean = act { controller.cancelPending(); true }
    fun canConfirmNow(): Boolean = controller.canConfirm(clock())

    /** Call only after the PIN prompt succeeded. */
    fun completePending(expected: PendingWeaken): Boolean = act { controller.completePending(expected, clock()) }

    /**
     * Android announced a shutdown or reboot: save every focus window's protected time now, so a clean restart loses
     * only the time the phone is off (see FocusWindow).
     */
    fun checkpointFocusNow() {
        controller.checkpointFocus(clock())
    }

    /** Re-push enforcement to the system (e.g. after the user grants a permission, or on app resume). */
    fun retryEnforcement() {
        lastFilterActive = null
        poke()
    }

    // ---- attempts ----

    /** Record a blocked open of [packageId] (coalesced) and return today's count for it. */
    fun recordAttempt(packageId: String): Int {
        val today = LocalDate.now().toString()
        if (coalescer.shouldCount(packageId, clock())) {
            attempts = attempts.recorded(packageId, today)
            try {
                attemptsFile.write(AttemptLog.encode(attempts))
            } catch (e: IOException) {
                // Stats are best-effort; blocking never depends on them.
            }
            poke()
        }
        return attempts.countFor(packageId, today)
    }

    /** The row label that blocks [packageId], or the ID itself. */
    fun labelFor(packageId: String): String =
        controller.list.items.firstOrNull { packageId in it.packages }?.label ?: packageId

    // ---- usage totals (package names and site names per hour; nothing else), only while signed in to nell sync ----

    /** True only while signed in to nell sync: the accessibility service samples nothing otherwise. */
    val usageCollecting: Boolean get() = usage.isCollecting

    /** Signed in: start counting from now with an empty ledger, so nothing from before the sign-in is ever sent. */
    fun startUsage() {
        usage.startCollecting(wallClock())
        saveUsage()
    }

    /** Keeps usage in step with the sign-in state; signed out stops counting and deletes everything not yet sent. */
    fun followSyncSignIn(signedIn: Boolean) {
        if (usage.follow(signedIn, wallClock())) saveUsage()
    }

    /** Another Firebase project: send every kept hour again. */
    fun forgetUsageUploads() {
        usage.forgetUploads()
        saveUsage()
    }

    /** Adds [seconds] of foreground use of [packageId] and, for a browser, of the site in its address bar. */
    fun recordUsage(packageId: String, host: String?, seconds: Int) {
        if (!usage.record(packageId, host, seconds, wallClock())) return
        unsavedSamples += 1
        if (unsavedSamples >= SAMPLES_PER_SAVE) saveUsage()
    }

    fun pendingUsageUploads(): List<UsageUpload> {
        usage.prune(wallClock())
        return usage.pendingUploads(wallClock())
    }

    fun markUsageUploaded(uploads: List<UsageUpload>) {
        usage.markUploaded(uploads)
        saveUsage()
    }

    // ---- runtime status reported by services ----

    fun setVpnRunning(running: Boolean, error: String?) {
        runtime = runtime.copy(vpnRunning = running, vpnError = error)
        poke()
    }

    fun setAccessibilityConnected(connected: Boolean) {
        runtime = runtime.copy(accessibilityConnected = connected)
        poke()
    }

    // ---- internals ----

    private inline fun act(block: () -> Boolean): Boolean {
        val result = block()
        poke()
        return result
    }

    /** Like act, for code outside the inline call sites (the remote target). */
    private fun actNow(block: () -> Boolean): Boolean {
        val result = block()
        poke()
        return result
    }

    private fun saveUsage() {
        unsavedSamples = 0
        try {
            usageFile.write(UsageMeter.encode(usage.ledger))
        } catch (e: IOException) {
            // Usage is best-effort; blocking never depends on it.
        }
    }

    private fun loadUsage(): UsageLedger =
        try {
            usageFile.read()?.let { UsageMeter.decode(it) } ?: UsageLedger()
        } catch (e: IOException) {
            UsageLedger()
        }

    private fun poke() {
        publish()
        wake.trySend(Unit)
    }

    private fun publish() {
        val now = clock()
        controller.tick(now)
        val e = controller.enforcement(now)
        _enforcement.value = e
        _state.value = buildState(now)
        syncVpn(e)
    }

    private fun buildState(now: Long): UiState {
        val list = controller.list
        val e = controller.enforcement(now)
        val today = LocalDate.now().toString()
        return UiState(
            list = list,
            pending = controller.pending,
            remainingWaitMs = controller.remainingWait(now),
            remainingConfirmMs = controller.remainingConfirm(now),
            canConfirm = controller.canConfirm(now),
            canChangeSettings = controller.canChangeSettings,
            enforcement = e,
            filterPauseRemainingMs = list.filterPause?.untilMonotonic?.takeIf { e.filterPaused }?.let { it - now },
            runtime = runtime,
            privateDnsStrict = PrivateDnsCheck.isStrict(context),
            problem = problem,
            attemptsToday = if (attempts.day == today) attempts.counts else emptyMap(),
            focusWindows = list.focusWindows,
            activeFocusIds = EnforcementPolicy.activeFocus(list, now, bootCount).map { it.id }.toSet(),
            focusRemainingMs = list.focusWindows.associate { it.id to it.remainingMs(now, bootCount) },
        )
    }

    /** Start or stop the VPN service when the filter's on/off intent changes (or on retry). */
    private fun syncVpn(e: Enforcement) {
        if (e.filterActive == lastFilterActive) return
        lastFilterActive = e.filterActive
        if (e.filterActive) {
            if (VpnService.prepare(context) != null) {
                runtime = runtime.copy(vpnRunning = false, vpnError = "VPN permission not granted. Open Setup to allow it.")
                _state.value = buildState(clock())
                return
            }
            sendToVpn(ServiceNames.ACTION_APPLY)
        } else if (runtime.vpnRunning) {
            sendToVpn(ServiceNames.ACTION_STOP)
        }
    }

    private fun sendToVpn(action: String) {
        try {
            context.startService(Intent(action).setClassName(context, ServiceNames.VPN_SERVICE))
        } catch (e: IllegalStateException) {
            // Background-start restriction. Opening the app retries via retryEnforcement().
            runtime = runtime.copy(vpnRunning = false, vpnError = "Couldn't start the web filter in the background. Open SiteBlock to retry.")
            _state.value = buildState(clock())
        } catch (e: SecurityException) {
            runtime = runtime.copy(vpnRunning = false, vpnError = "Android refused to start the web filter: ${e.message}")
            _state.value = buildState(clock())
        }
    }

    private fun save(list: BlockList) {
        problem = try {
            listFile.write(BlockListCodec.encode(list))
            null
        } catch (e: IOException) {
            "Couldn't save your block list: ${e.message}"
        }
    }

    private fun loadList(): BlockList {
        val text = try {
            listFile.read()
        } catch (e: IOException) {
            // Retry once; if it still fails, keep a copy so the next save can't silently destroy the list.
            try {
                listFile.read()
            } catch (again: IOException) {
                listFile.backupTo("blocklist.unreadable.json")
                problem = "Couldn't read your block list (${again.message}). A copy is kept as blocklist.unreadable.json."
                return BlockList()
            }
        } ?: return BlockList()
        return try {
            BlockListCodec.decode(text)
        } catch (e: IllegalArgumentException) {
            listFile.backupTo("blocklist.corrupt.json")
            problem = "Your saved block list couldn't be read and was reset. A copy is kept as blocklist.corrupt.json."
            BlockList()
        }
    }

    private fun loadAttempts(): AttemptLog =
        try {
            attemptsFile.read()?.let { AttemptLog.decode(it) } ?: AttemptLog()
        } catch (e: IOException) {
            AttemptLog()
        }

    private companion object {
        /** Save usage about once a minute (12 samples of 5 s), not on every sample. */
        const val SAMPLES_PER_SAVE = 12
    }
}
