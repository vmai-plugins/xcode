package digital.vmstudio.xserver

import java.io.ByteArrayOutputStream
import java.io.InputStream

internal data class XServerHttpRequest(
    val method: String,
    val path: String,
    val version: String,
    val headers: Map<String, String>,
)

internal sealed interface XServerParseResult {
    data class Request(val value: XServerHttpRequest) : XServerParseResult
    data class Rejected(val status: Int, val code: String) : XServerParseResult
}

/** Strict, bounded parser for the deliberately small X-Server HTTP control surface. */
internal object XServerHttpParser {
    private const val MAX_REQUEST_LINE_BYTES = 2_048
    private const val MAX_HEADER_LINE_BYTES = 4_096
    private const val MAX_HEADER_BYTES = 16_384
    private const val MAX_HEADER_COUNT = 32

    fun read(input: InputStream): XServerParseResult {
        val requestLine = readLine(input, MAX_REQUEST_LINE_BYTES)
            ?: return XServerParseResult.Rejected(400, "invalid_request")
        val parts = requestLine.split(' ')
        if (parts.size != 3 || parts.any(String::isBlank) || parts[2] != "HTTP/1.1") {
            return XServerParseResult.Rejected(400, "invalid_request_line")
        }

        val headers = linkedMapOf<String, String>()
        var totalBytes = 0
        var count = 0
        while (true) {
            val line = readLine(input, MAX_HEADER_LINE_BYTES)
                ?: return XServerParseResult.Rejected(400, "invalid_headers")
            totalBytes += line.toByteArray(Charsets.UTF_8).size
            count++
            if (totalBytes > MAX_HEADER_BYTES || count > MAX_HEADER_COUNT) {
                return XServerParseResult.Rejected(431, "headers_too_large")
            }
            if (line.isEmpty()) break

            val separator = line.indexOf(':')
            if (separator <= 0) return XServerParseResult.Rejected(400, "invalid_header")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            if (name.isBlank() || name in headers) {
                return XServerParseResult.Rejected(400, "duplicate_or_invalid_header")
            }
            headers[name] = value
        }

        return XServerParseResult.Request(
            XServerHttpRequest(
                method = parts[0],
                path = parts[1],
                version = parts[2],
                headers = headers,
            ),
        )
    }

    private fun readLine(input: InputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= maxBytes) {
            val value = input.read()
            if (value == -1) return null
            if (value == '\n'.code) {
                val line = bytes.toByteArray()
                val length = if (line.lastOrNull() == '\r'.code.toByte()) line.size - 1 else line.size
                return line.copyOf(length).toString(Charsets.UTF_8)
            }
            bytes.write(value)
        }
        return null
    }
}
