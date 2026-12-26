package today.siteblock.android.system

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import today.siteblock.core.ProtectedAppCheck

/** Packages nell may never block remotely, as this phone reports them (on top of PackageId.remoteNeverBlock). */
object SystemApps {
    /**
     * True if [packageName] is installed as a system app (or an updated one), is a home screen app, is an enabled or
     * the default keyboard, is the default SMS or phone app, or can't be found.
     * SiteBlock holds QUERY_ALL_PACKAGES, so "not found" means not installed; it still fails closed (see
     * ProtectedAppCheck), so nell can't block an app before it is installed.
     */
    fun isProtected(context: Context, packageName: String): Boolean = check(context)(packageName)

    @Suppress("DEPRECATION") // flag-int overloads: the Flags variants are API 33+
    private fun check(context: Context): ProtectedAppCheck {
        val pm = context.packageManager
        return ProtectedAppCheck(
            isSystemApp = { pkg ->
                try {
                    pm.getApplicationInfo(pkg, 0).flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                }
            },
            homeApps = {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                pm.queryIntentActivities(home, 0).map { it.activityInfo.packageName }.toSet()
            },
            essentialApps = {
                val keyboards = context.getSystemService(InputMethodManager::class.java)
                    ?.enabledInputMethodList.orEmpty().map { it.packageName }
                val defaultKeyboard = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                    ?.let { ComponentName.unflattenFromString(it)?.packageName }
                val sms = Telephony.Sms.getDefaultSmsPackage(context)
                val dialer = context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
                (keyboards + listOfNotNull(defaultKeyboard, sms, dialer)).toSet()
            },
        )
    }
}
