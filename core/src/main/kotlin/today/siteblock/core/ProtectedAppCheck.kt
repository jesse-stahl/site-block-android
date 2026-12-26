package today.siteblock.core

/**
 * The phone's half of "may nell block this app?": true (protected) for a package installed as a system app (or an
 * updated one), for a home screen app, for an essential app (a keyboard, the default SMS app or the default phone app:
 * blocking one could leave no way to type the PIN or make a call), and for a package the phone can't see (not
 * installed, hidden from SiteBlock, or a lookup that fails). Failing closed means nell can't block an app before it is
 * installed, but a hidden system package can never slip through as "unknown". [isSystemApp] returns null when the
 * package isn't found. [essentialApps] lists the enabled and default input methods and the default SMS and dialer apps.
 */
class ProtectedAppCheck(
    private val isSystemApp: (String) -> Boolean?,
    private val homeApps: () -> Set<String>,
    private val essentialApps: () -> Set<String> = { emptySet() },
) : (String) -> Boolean {
    override fun invoke(packageName: String): Boolean {
        val system = try {
            isSystemApp(packageName)
        } catch (e: RuntimeException) {
            null
        }
        if (system != false) return true
        return try {
            packageName in homeApps() || packageName in essentialApps()
        } catch (e: RuntimeException) {
            true
        }
    }
}
