package today.siteblock.core.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserUrlBarsTest {
    @Test fun readsOnlyTheHost() {
        assertEquals("reddit.com", BrowserUrlBars.hostFrom("reddit.com/r/androiddev"))
        assertEquals("m.youtube.com", BrowserUrlBars.hostFrom("https://m.youtube.com/watch?v=abc"))
        assertNull(BrowserUrlBars.hostFrom("how to bake bread"))
        assertNull(BrowserUrlBars.hostFrom("weather"))
        assertNull(BrowserUrlBars.hostFrom(""))
        assertNull(BrowserUrlBars.hostFrom(null))
    }

    @Test fun knowsTheCommonBrowsers() {
        assertEquals("com.android.chrome:id/url_bar", BrowserUrlBars.viewIds["com.android.chrome"])
        assertEquals("org.mozilla.firefox:id/mozac_browser_toolbar_url_view", BrowserUrlBars.viewIds["org.mozilla.firefox"])
        assertNull(BrowserUrlBars.viewIds["com.instagram.android"])
    }
}
