package digital.vmstudio.code.feature.browser

import java.net.URI
import java.net.URLEncoder

internal fun normalizeBrowserUrl(rawUrl: String): String {
    val value = rawUrl.trim()
    if (value.isBlank() || value.equals("about:blank", ignoreCase = true)) return "about:blank"
    val explicitScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(value)
    val candidate = if (explicitScheme) value else "https://$value"
    val uri = runCatching { URI(candidate) }.getOrNull()
    if (explicitScheme) {
        return if (uri?.scheme?.lowercase() in setOf("http", "https") && !uri?.host.isNullOrBlank()) {
            candidate
        } else "about:blank"
    }
    if (uri?.host != null && (uri.host.contains('.') || uri.host == "localhost" || uri.host.contains(':'))) {
        return candidate
    }
    return "https://www.google.com/search?q=${URLEncoder.encode(value, "UTF-8")}"
}
