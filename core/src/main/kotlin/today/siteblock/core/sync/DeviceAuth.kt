package today.siteblock.core.sync

import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Firebase Auth for this phone's own limited login (android-device@nell.invalid, claim device: "android").
 * The password is typed once; only the refresh token is kept. Blocking: call from Dispatchers.IO.
 */
class DeviceAuth(
    private val config: SyncConfig,
    private val http: HttpTransport,
    private val tokens: TokenStore,
    private val clock: () -> Long,
) {
    private var cached: String? = null
    private var expiresAt = 0L

    val isSignedIn: Boolean get() = tokens.load() != null

    @Synchronized
    fun signIn(password: String) {
        if (!config.isComplete) throw SyncException(NOT_CONFIGURED)
        val body = buildJsonObject {
            put("email", SyncConfig.EMAIL)
            put("password", password)
            put("returnSecureToken", true)
        }.toString()
        val json = post("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${enc(config.apiKey)}", "application/json", body)
        val id = json.str("idToken")
        val refresh = json.str("refreshToken")
        if (id == null || refresh == null) throw SyncException(BAD_REPLY)
        tokens.save(refresh)
        cached = id
        expiresAt = clock() + lifetimeMs(json["expiresIn"])
    }

    /** A valid ID token, refreshed when it has less than 5 minutes left. */
    @Synchronized
    fun idToken(): String {
        cached?.let { if (expiresAt - clock() > REFRESH_MARGIN_MS) return it }
        if (!config.isComplete) throw SyncException(NOT_CONFIGURED)
        val refresh = tokens.load() ?: throw SyncException("Not signed in to nell sync.")
        val json = try {
            post(
                "https://securetoken.googleapis.com/v1/token?key=${enc(config.apiKey)}",
                "application/x-www-form-urlencoded",
                "grant_type=refresh_token&refresh_token=${enc(refresh)}",
            )
        } catch (e: SyncException) {
            // Revoked (password reset or user disabled): sign in again.
            if (e.status in 400..403) tokens.save(null)
            throw e
        }
        val id = json.str("id_token") ?: throw SyncException(BAD_REPLY)
        json.str("refresh_token")?.takeIf { it != refresh }?.let { tokens.save(it) }
        cached = id
        expiresAt = clock() + lifetimeMs(json["expires_in"])
        return id
    }

    /** Drops the cached ID token (after a 401), so the next call refreshes. */
    @Synchronized
    fun invalidate() {
        cached = null
    }

    @Synchronized
    fun signOut() {
        cached = null
        tokens.save(null)
    }

    private fun post(url: String, contentType: String, body: String): JsonObject {
        val res = http.send(HttpRequest("POST", url, mapOf("Content-Type" to contentType), body))
        if (res.status !in 200..299) throw SyncException("Sign-in problem: ${errorMessage(res.body)}", res.status)
        return runCatching { Json.parseToJsonElement(res.body) as? JsonObject }.getOrNull() ?: throw SyncException(BAD_REPLY)
    }

    companion object {
        const val REFRESH_MARGIN_MS = 300_000L
        private const val NOT_CONFIGURED = "Enter the Firebase project id and Web API key first."
        private const val BAD_REPLY = "Unexpected reply from Firebase."

        fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

        private fun lifetimeMs(value: JsonElement?): Long = ((value as? JsonPrimitive)?.content?.toLongOrNull() ?: 3600L) * 1000
    }
}
