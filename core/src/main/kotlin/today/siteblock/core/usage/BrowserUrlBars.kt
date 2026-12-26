package today.siteblock.core.usage

import today.siteblock.core.Domain

/**
 * Where common browsers show the address, so the accessibility service can total time per site. Only the host is
 * ever kept (Domain.normalize); the rest of the address is dropped immediately.
 */
object BrowserUrlBars {
    val viewIds: Map<String, String> = mapOf(
        "com.android.chrome" to "com.android.chrome:id/url_bar",
        "com.chrome.beta" to "com.chrome.beta:id/url_bar",
        "com.brave.browser" to "com.brave.browser:id/url_bar",
        "com.microsoft.emmx" to "com.microsoft.emmx:id/url_bar",
        "com.vivaldi.browser" to "com.vivaldi.browser:id/url_bar",
        "com.sec.android.app.sbrowser" to "com.sec.android.app.sbrowser:id/location_bar_edit_text",
        "org.mozilla.firefox" to "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
        "com.opera.browser" to "com.opera.browser:id/url_field",
    )

    /** The host shown in an address bar ("reddit.com/r/x", "https://m.youtube.com/…"), or null for anything else. */
    fun hostFrom(text: String?): String? {
        val t = text?.trim() ?: return null
        if (t.isEmpty() || ' ' in t) return null
        return Domain.normalize(t)
    }
}
