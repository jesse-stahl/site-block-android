package today.siteblock.core.sync

import kotlinx.serialization.Serializable

/**
 * nell sync settings (sync-config.json). Neither value is a secret: the project id is a name and the Firebase Web API
 * key is a public identifier; security comes from the device login and Firestore rules.
 */
@Serializable
data class SyncConfig(val projectId: String = "", val apiKey: String = "") {
    val isComplete: Boolean get() = PROJECT.matches(projectId) && API_KEY.matches(apiKey)

    companion object {
        const val DEVICE_ID = "android"
        const val EMAIL = "android-device@nell.invalid"
        private val PROJECT = Regex("^[a-z0-9-]{4,40}$")
        private val API_KEY = Regex("^[A-Za-z0-9_-]{10,100}$")
    }
}

/** Where the refresh token lives: Keystore-encrypted in the app, memory in tests. */
interface TokenStore {
    fun load(): String?
    fun save(token: String?)
}
