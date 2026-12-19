package digital.vmstudio.code.feature.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserAddressTest {
    @Test
    fun `explicit web addresses remain usable`() {
        assertEquals("https://example.com/a?q=1", normalizeBrowserUrl(" https://example.com/a?q=1 "))
        assertEquals("http://localhost:3000", normalizeBrowserUrl("http://localhost:3000"))
        assertEquals("https://example.com", normalizeBrowserUrl("example.com"))
    }

    @Test
    fun `search terms are encoded and unsafe schemes are not opened`() {
        assertEquals("https://www.google.com/search?q=build+android+apk", normalizeBrowserUrl("build android apk"))
        assertEquals("about:blank", normalizeBrowserUrl("file:///etc/passwd"))
        assertEquals("about:blank", normalizeBrowserUrl("https://"))
        assertEquals("about:blank", normalizeBrowserUrl(""))
    }
}
