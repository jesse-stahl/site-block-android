package today.siteblock.android.system

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/** Packages nell may never block remotely, as this phone reports them (on top of PackageId.remoteNeverBlock). */
object SystemApps {
    /**
     * True if [packageName] is installed as a system app (or an updated one), or is a home screen app. A package that
     * isn't installed (or isn't visible to SiteBlock) is not protected here: nell may block an app before it's installed.
     */
    @Suppress("DEPRECATION") // flag-int overloads: the Flags variants are API 33+
    fun isProtected(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        val flags = try {
            pm.getApplicationInfo(packageName, 0).flags
        } catch (e: PackageManager.NameNotFoundException) {
            0
        }
        if (flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) return true
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return pm.queryIntentActivities(home, 0).any { it.activityInfo.packageName == packageName }
    }
}
