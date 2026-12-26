package today.siteblock.core.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageMeterTest {
    /** 2026-12-01 12:00 UTC. */
    private val t0 = 1_796_126_400_000L

    @Test fun hourKeysAreUtc() {
        assertEquals("2026-12-01T12", HourKey.of(t0))
        assertEquals("2026-12-01T12", HourKey.of(t0 + 3_599_999))
        assertEquals("2026-12-01T13", HourKey.of(t0 + 3_600_000))
    }

    /** Signed in to nell sync a week before [t0]. */
    private fun signedIn() = UsageMeter().apply { startCollecting(t0 - 7 * 86_400_000L) }

    @Test fun nothingIsCountedBeforeSignIn() {
        val m = UsageMeter()
        assertFalse(m.record("com.android.chrome", "reddit.com", 5, t0 - 6 * 86_400_000L))
        assertTrue(m.pendingUploads(t0).isEmpty())
    }

    @Test fun keepsOnlyPackageNamesAndBareDomains() {
        val m = signedIn()
        assertTrue(m.record("com.android.chrome", "https://www.Reddit.com/r/x?q=secret#f", 5, t0))
        assertFalse(m.record("not an app", "localhost", 5, t0))
        assertTrue(m.record(null, "news.ycombinator.com", 5, t0))
        assertFalse(m.record("com.android.systemui", null, 5, t0))
        val bucket = m.ledger.hours.getValue("2026-12-01T12")
        assertEquals(mapOf("com.android.chrome" to 5), bucket.apps)
        assertEquals(mapOf("reddit.com" to 5, "news.ycombinator.com" to 5), bucket.domains)
        val saved = UsageMeter.encode(m.ledger)
        assertFalse("secret" in saved)
        assertFalse("/r/" in saved)
    }

    @Test fun capsEachTotalAtAnHour() {
        val m = signedIn()
        repeat(800) { m.record("com.android.chrome", "x.com", 5, t0) }
        assertEquals(3600, m.ledger.hours.getValue("2026-12-01T12").apps["com.android.chrome"])
        assertEquals(3600, m.ledger.hours.getValue("2026-12-01T12").domains["x.com"])
    }

    @Test fun uploadsOnlyChangedHoursAndTheTopEntries() {
        val m = signedIn()
        for (i in 0 until 120) m.record("com.example.app$i", null, i + 1, t0)
        m.record("com.android.chrome", "x.com", 5, t0 - 3_600_000)
        var uploads = m.pendingUploads(t0)
        assertEquals(listOf("2026-12-01T11", "2026-12-01T12"), uploads.map { it.hour })
        assertEquals(UsageMeter.MAX_APPS, uploads.last().apps.size)
        assertEquals(120, uploads.last().apps["com.example.app119"])
        assertNull(uploads.last().apps["com.example.app0"])
        m.markUploaded(uploads)
        assertTrue(m.pendingUploads(t0).isEmpty())
        m.record("com.android.chrome", null, 5, t0)
        uploads = m.pendingUploads(t0)
        assertEquals(listOf("2026-12-01T12"), uploads.map { it.hour })
    }

    @Test fun dropsHoursOlderThanAWeek() {
        val m = UsageMeter().apply { startCollecting(t0 - 9 * 86_400_000L) }
        m.record("com.android.chrome", null, 5, t0 - 8 * 86_400_000L)
        m.record("com.android.chrome", null, 5, t0)
        assertEquals(listOf("2026-12-01T12"), m.pendingUploads(t0).map { it.hour })
        assertTrue(m.prune(t0))
        assertEquals(setOf("2026-12-01T12"), m.ledger.hours.keys)
        assertTrue(m.isCollecting)
    }

    @Test fun signingInStartsEmptyAndNeverUploadsEarlierHours() {
        val m = signedIn()
        m.record("com.android.chrome", "reddit.com", 5, t0 - 86_400_000L)
        m.startCollecting(t0)
        assertTrue(m.pendingUploads(t0).isEmpty())
        assertTrue(m.record("com.android.chrome", "reddit.com", 5, t0 + 60_000))
        assertEquals(listOf("2026-12-01T12"), m.pendingUploads(t0 + 60_000).map { it.hour })
    }

    @Test fun aClockSetBackAfterSignInStillCounts() {
        val m = UsageMeter().apply { startCollecting(t0) }
        // Use after the sign-in, stamped with a clock set back an hour: it counts, under the hour the clock shows.
        assertTrue(m.record("com.android.chrome", "reddit.com", 5, t0 - 3_600_000L))
        assertEquals(listOf("2026-12-01T11"), m.pendingUploads(t0 - 3_600_000L).map { it.hour })
    }

    @Test fun signingOutStopsCountingAndDeletesUnsentUsage() {
        val m = signedIn()
        m.record("com.android.chrome", "reddit.com", 5, t0)
        assertTrue(m.stopCollecting())
        assertEquals(UsageLedger(), m.ledger)
        assertFalse(m.record("com.android.chrome", "reddit.com", 5, t0))
        assertTrue(m.pendingUploads(t0).isEmpty())
        assertFalse(m.stopCollecting())
    }

    @Test fun followsTheSignInState() {
        val m = UsageMeter()
        assertFalse(m.follow(signedIn = false, wallNow = t0))
        assertTrue(m.follow(signedIn = true, wallNow = t0))
        assertTrue(m.isCollecting)
        m.record("com.android.chrome", null, 5, t0)
        assertFalse(m.follow(signedIn = true, wallNow = t0 + 60_000))
        assertEquals(1, m.pendingUploads(t0).size)
        assertTrue(m.follow(signedIn = false, wallNow = t0 + 60_000))
        assertEquals(UsageLedger(), m.ledger)
    }

    @Test fun aNewSignInStartsAFreshLedgerSoNothingIsResent() {
        // Switching Firebase project signs in again: sent and unsent hours alike are gone, never sent to the new one.
        val m = signedIn()
        m.record("com.android.chrome", null, 5, t0 - 3_600_000)
        m.markUploaded(m.pendingUploads(t0))
        m.record("com.android.chrome", null, 5, t0)
        assertEquals(listOf("2026-12-01T12"), m.pendingUploads(t0).map { it.hour })
        m.startCollecting(t0 + 60_000)
        assertTrue(m.pendingUploads(t0 + 60_000).isEmpty())
        assertEquals(UsageLedger(collectingSince = t0 + 60_000), m.ledger)
    }

    @Test fun savesAndLoadsAndNeverThrowsOnJunk() {
        val m = signedIn()
        m.record("com.android.chrome", "x.com", 5, t0)
        assertEquals(m.ledger, UsageMeter.decode(UsageMeter.encode(m.ledger)))
        assertEquals(UsageLedger(), UsageMeter.decode("not json"))
    }
}
