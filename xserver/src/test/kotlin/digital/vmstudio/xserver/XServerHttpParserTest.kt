package digital.vmstudio.xserver

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerHttpParserTest {

    @Test
    fun `parses valid request and normalizes header names`() {
        val input = request(
            "GET /health HTTP/1.1\r\nAuthorization: Bearer abc\r\nHost: phone.local\r\n\r\n",
        )

        val result = XServerHttpParser.read(input)
        assertTrue(result is XServerParseResult.Request)
        val parsed = (result as XServerParseResult.Request).value
        assertEquals("GET", parsed.method)
        assertEquals("/health", parsed.path)
        assertEquals("Bearer abc", parsed.headers["authorization"])
    }

    @Test
    fun `rejects duplicate authorization headers`() {
        val result = XServerHttpParser.read(
            request("GET /health HTTP/1.1\r\nAuthorization: one\r\nauthorization: two\r\n\r\n"),
        )

        assertEquals(XServerParseResult.Rejected(400, "duplicate_or_invalid_header"), result)
    }

    @Test
    fun `rejects oversized request line`() {
        val longPath = "/" + "x".repeat(2_100)
        val result = XServerHttpParser.read(request("GET $longPath HTTP/1.1\r\n\r\n"))

        assertEquals(XServerParseResult.Rejected(400, "invalid_request"), result)
    }

    @Test
    fun `rejects excessive header count`() {
        val headers = (1..40).joinToString("") { "X-$it: value\r\n" }
        val result = XServerHttpParser.read(request("GET /health HTTP/1.1\r\n$headers\r\n"))

        assertEquals(XServerParseResult.Rejected(431, "headers_too_large"), result)
    }

    @Test
    fun `rejects malformed request version`() {
        val result = XServerHttpParser.read(request("GET /health HTTP/1.0\r\n\r\n"))

        assertEquals(XServerParseResult.Rejected(400, "invalid_request_line"), result)
    }

    private fun request(value: String) = ByteArrayInputStream(value.toByteArray(Charsets.UTF_8))
}
