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

    @Test fun keepsOnlyPackageNamesAndBareDomains() {
        val m = UsageMeter()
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
        val m = UsageMeter()
        repeat(800) { m.record("com.android.chrome", "x.com", 5, t0) }
        assertEquals(3600, m.ledger.hours.getValue("2026-12-01T12").apps["com.android.chrome"])
        assertEquals(3600, m.ledger.hours.getValue("2026-12-01T12").domains["x.com"])
    }

    @Test fun uploadsOnlyChangedHoursAndTheTopEntries() {
        val m = UsageMeter()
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
        val m = UsageMeter()
        m.record("com.android.chrome", null, 5, t0 - 8 * 86_400_000L)
        m.record("com.android.chrome", null, 5, t0)
        assertEquals(listOf("2026-12-01T12"), m.pendingUploads(t0).map { it.hour })
        assertTrue(m.prune(t0))
        assertEquals(setOf("2026-12-01T12"), m.ledger.hours.keys)
    }

    @Test fun savesAndLoadsAndNeverThrowsOnJunk() {
        val m = UsageMeter()
        m.record("com.android.chrome", "x.com", 5, t0)
        assertEquals(m.ledger, UsageMeter.decode(UsageMeter.encode(m.ledger)))
        assertEquals(UsageLedger(), UsageMeter.decode("not json"))
    }
}
