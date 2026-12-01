package today.siteblock.core

/**
 * The phone's half of "may nell block this app?": true (protected) for a package installed as a system app (or an
 * updated one), for a home screen app, and for a package the phone can't see (not installed, hidden from SiteBlock, or
 * a lookup that fails). Failing closed means nell can't block an app before it is installed, but a hidden system
 * package can never slip through as "unknown". [isSystemApp] returns null when the package isn't found.
 */
class ProtectedAppCheck(
    private val isSystemApp: (String) -> Boolean?,
    private val homeApps: () -> Set<String>,
) : (String) -> Boolean {
    override fun invoke(packageName: String): Boolean {
        val system = try {
            isSystemApp(packageName)
        } catch (e: RuntimeException) {
            null
        }
        if (system != false) return true
        return try {
            packageName in homeApps()
        } catch (e: RuntimeException) {
            true
        }
    }
}
