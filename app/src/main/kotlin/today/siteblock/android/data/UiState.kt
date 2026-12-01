package today.siteblock.android.data

import today.siteblock.core.BlockList
import today.siteblock.core.Enforcement
import today.siteblock.core.FocusWindow
import today.siteblock.core.PendingWeaken

/** Live status reported by the services themselves (not derivable from the block list). */
data class RuntimeStatus(
    val vpnRunning: Boolean = false,
    val vpnError: String? = null,
    val accessibilityConnected: Boolean = false,
)

/** Everything the UI renders. Rebuilt on every change and every tick. */
data class UiState(
    val list: BlockList,
    val pending: PendingWeaken?,
    val remainingWaitMs: Long?,
    val remainingConfirmMs: Long?,
    val canConfirm: Boolean,
    val canChangeSettings: Boolean,
    val enforcement: Enforcement,
    /** Time left on a timed filter pause; null if not paused or paused until resumed. */
    val filterPauseRemainingMs: Long?,
    val runtime: RuntimeStatus,
    val privateDnsStrict: Boolean,
    /** A load/save problem to show the user, if any. */
    val problem: String?,
    /** Today's blocked-open counts by package. */
    val attemptsToday: Map<String, Int>,
    /** Focus windows from nell, active or still to come. */
    val focusWindows: List<FocusWindow> = emptyList(),
    /** Ids of the windows blocking right now. */
    val activeFocusIds: Set<String> = emptySet(),
    /** Per window: protected time until it starts (not started yet) or until it ends (on now). */
    val focusRemainingMs: Map<String, Long> = emptyMap(),
) {
    /** Why blocking (or a focus window, also one still to come) is on but not fully enforced. Empty when fully enforced or nothing is guarded. Never lie about status. */
    val enforcementGaps: List<String>
        get() {
            if (!enforcement.guardActive) return emptyList()
            val gaps = mutableListOf<String>()
            if (!runtime.accessibilityConnected) {
                gaps += "App blocking and settings protection are off. Turn on SiteBlock in Settings → Accessibility → Installed apps."
            }
            if (enforcement.filterActive && !runtime.vpnRunning) {
                gaps += runtime.vpnError ?: "The web filter isn't running."
            }
            if (enforcement.filterActive && privateDnsStrict) {
                gaps += "Private DNS is set to a specific provider, which skips the web filter. Set it to Off or Automatic."
            }
            return gaps
        }
}
