package today.siteblock.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import today.siteblock.core.sync.BlockTarget

class FocusEnforcementTest {
    private val wall0 = 1_796_126_400_000L
    private val x = BlockTarget(BlockTarget.Kind.DOMAIN, "x.com")
    private val insta = BlockTarget(BlockTarget.Kind.APP, "com.instagram.android")
    private fun window(vararg targets: BlockTarget) =
        FocusWindow("f1", "prop001", targets.toList(), wall0, wall0 + 3_600_000, checkpointMonotonic = 0, bootCount = 1)

    @Test fun aWindowAddsToTheListWhenBlockingIsOn() {
        val list = BlockList(blockingOn = true).withDomain("reddit.com")!!.copy(focusWindows = listOf(window(x, insta)))
        val e = EnforcementPolicy.compute(list, 0, 1)
        assertTrue(e.blockingOn && e.focusActive)
        assertTrue(e.filterDomains.containsAll(listOf("reddit.com", "x.com")))
        assertEquals(setOf("com.instagram.android"), e.appPackages)
    }

    @Test fun aWindowWhoseProtectedTimeIsUpIsNotEnforced() {
        val list = BlockList().copy(focusWindows = listOf(window(x)))
        assertTrue(EnforcementPolicy.compute(list, 3_599_999, 1).focusActive)
        assertEquals(Enforcement.OFF, EnforcementPolicy.compute(list, 3_600_000, 1))
    }

    @Test fun neverBlockAppsStayAllowedInAWindow() {
        val list = BlockList().copy(focusWindows = listOf(window(BlockTarget(BlockTarget.Kind.APP, "com.android.settings"))))
        val e = EnforcementPolicy.compute(list, 0, 1)
        assertTrue(e.focusActive)
        assertTrue(e.appPackages.isEmpty())
    }

    @Test fun aPausedFilterStaysPausedButTheWindowsAppsAreBlocked() {
        val list = BlockList(blockingOn = true, filterPause = FilterPause(null, 1)).copy(focusWindows = listOf(window(x, insta)))
        val e = EnforcementPolicy.compute(list, 0, 1)
        assertTrue(e.filterPaused)
        assertFalse(e.filterActive)
        assertTrue("com.instagram.android" in e.appPackages)
    }
}
