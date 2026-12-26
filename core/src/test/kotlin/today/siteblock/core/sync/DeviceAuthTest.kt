package today.siteblock.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeviceAuthTest {
    private val config = SyncConfig("nell-abc", "AIzaTESTKEY123")

    @Test fun signInKeepsOnlyTheRefreshToken() {
        val http = FakeTransport(mutableListOf(200 to """{"idToken":"id1","refreshToken":"r1","expiresIn":"3600"}"""))
        val tokens = MemoryTokens()
        val auth = DeviceAuth(config, http, tokens) { 0L }
        auth.signIn("hunter2-password")
        assertEquals("r1", tokens.token)
        assertTrue(auth.isSignedIn)
        assertEquals("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=AIzaTESTKEY123", http.requests[0].url)
        assertTrue(http.requests[0].body.contains("\"email\":\"android-device@nell.invalid\""))
        assertEquals("id1", auth.idToken())
        assertEquals(1, http.requests.size)
    }

    @Test fun refreshesShortlyBeforeExpiry() {
        val http = FakeTransport(mutableListOf(200 to """{"id_token":"id2","refresh_token":"r2","expires_in":"3600"}"""))
        val tokens = MemoryTokens("r1")
        var now = 0L
        val auth = DeviceAuth(config, http, tokens) { now }
        assertEquals("id2", auth.idToken())
        assertEquals("r2", tokens.token)
        assertEquals("https://securetoken.googleapis.com/v1/token?key=AIzaTESTKEY123", http.requests[0].url)
        assertEquals("grant_type=refresh_token&refresh_token=r1", http.requests[0].body)
        now = 3_200_000
        auth.idToken()
        assertEquals("more than 5 minutes left: cached", 1, http.requests.size)
        now = 3_400_000
        http.replies += 200 to """{"id_token":"id3","expires_in":"3600"}"""
        assertEquals("id3", auth.idToken())
        assertEquals("r2", tokens.token)
    }

    @Test fun aRevokedRefreshTokenSignsOut() {
        val http = FakeTransport(mutableListOf(400 to """{"error":{"code":400,"message":"TOKEN_EXPIRED"}}"""))
        val tokens = MemoryTokens("r1")
        val auth = DeviceAuth(config, http, tokens) { 0L }
        try {
            auth.idToken()
            fail("expected an error")
        } catch (e: SyncException) {
            assertEquals(400, e.status)
            assertTrue(e.message.orEmpty().contains("TOKEN_EXPIRED"))
        }
        assertNull(tokens.token)
        assertFalse(auth.isSignedIn)
    }

    @Test fun aWrongPasswordIsNeverEchoed() {
        val http = FakeTransport(mutableListOf(400 to """{"error":{"code":400,"message":"INVALID_LOGIN_CREDENTIALS"}}"""))
        val tokens = MemoryTokens()
        try {
            DeviceAuth(config, http, tokens) { 0L }.signIn("hunter2-password")
            fail("expected an error")
        } catch (e: SyncException) {
            assertTrue(e.message.orEmpty().contains("INVALID_LOGIN_CREDENTIALS"))
            assertFalse(e.message.orEmpty().contains("hunter2"))
        }
        assertNull(tokens.token)
    }

    @Test fun needsConfigAndASignIn() {
        assertFalse(SyncConfig("Bad Project", "AIzaTESTKEY123").isComplete)
        assertTrue(config.isComplete)
        try {
            DeviceAuth(SyncConfig(), FakeTransport(), MemoryTokens()) { 0L }.idToken()
            fail("expected an error")
        } catch (e: SyncException) {
            assertTrue(e.message.orEmpty().contains("project id"))
        }
        try {
            DeviceAuth(config, FakeTransport(), MemoryTokens()) { 0L }.idToken()
            fail("expected an error")
        } catch (e: SyncException) {
            assertTrue(e.message.orEmpty().contains("Not signed in"))
        }
    }
}
