package today.siteblock.android.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import today.siteblock.android.repository

/**
 * Boot and app update (from the manifest): starting the process creates the repository; this also re-pushes
 * enforcement (starts the web filter). Shutdown and reboot (registered at run time by [registerForShutdown], because
 * Android delivers ACTION_SHUTDOWN only to receivers registered in code): saves the focus windows' protected time.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> context.repository.retryEnforcement()
            Intent.ACTION_SHUTDOWN, Intent.ACTION_REBOOT, QUICKBOOT_POWEROFF -> context.repository.checkpointFocusNow()
        }
    }

    companion object {
        /** HTC and some other OEMs send this instead of ACTION_SHUTDOWN on a fast power-off. */
        private const val QUICKBOOT_POWEROFF = "android.intent.action.QUICKBOOT_POWEROFF"

        /**
         * Call once from Application.onCreate. Exported so the OEM power-off broadcast (sent by a system app, not the
         * framework) arrives; any app sending it only makes SiteBlock save a checkpoint early, which is harmless.
         */
        fun registerForShutdown(context: Context) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SHUTDOWN)
                addAction(Intent.ACTION_REBOOT)
                addAction(QUICKBOOT_POWEROFF)
            }
            ContextCompat.registerReceiver(context, BootReceiver(), filter, ContextCompat.RECEIVER_EXPORTED)
        }
    }
}
