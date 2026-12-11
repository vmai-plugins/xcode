package digital.vmstudio.code.core.ai.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Configuration for an external Model Context Protocol (MCP) server.
 * Supports Streamable HTTP (`STREAMABLE_HTTP`), HTTP JSON-RPC, and the WordPress REST MCP bridge.
 */
@Serializable
data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val endpointUrl: String,
    val apiKey: String? = null,
    val apiKeyCredentialId: String? = null,
    val isEnabled: Boolean = true,
    val serverType: String = "HTTP", // "HTTP", "STREAMABLE_HTTP", "WORDPRESS"
    val projectPath: String? = null,
    val description: String = "",
) {
    val hasAuthCredential: Boolean
        get() = !apiKeyCredentialId.isNullOrBlank() || !apiKey.isNullOrBlank()
}

/**
 * Tool metadata advertised by an MCP server via `tools/list`.
 */
@Serializable
data class McpToolDefinition(
    val name: String,
    val description: String = "",
    val inputSchema: JsonObject = buildJsonObject { put("type", "object") },
)

/**
 * Resource metadata advertised by an MCP server via `resources/list`.
 */
@Serializable
data class McpResourceDefinition(
    val uri: String,
    val name: String,
    val description: String = "",
    val mimeType: String? = null,
)

@Serializable
data class McpJsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: String = UUID.randomUUID().toString(),
    val method: String,
    val params: JsonElement? = null,
)

@Serializable
data class McpJsonRpcResponse(
    val jsonrpc: String = "2.0",
    val id: String? = null,
    val result: JsonElement? = null,
    val error: McpJsonRpcError? = null,
)

@Serializable
data class McpJsonRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

/** Single URL normalization helper shared across [McpClient] and [McpManager]. */
object McpEndpointNormalizer {
    fun isLocalHost(endpoint: String): Boolean {
        val raw = endpoint.trim()
        val uri = runCatching {
            java.net.URI(if (raw.contains("://")) raw else "https://$raw")
        }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        val octets = host.split('.').mapNotNull(String::toIntOrNull)
        if (octets.size != 4 || octets.any { it !in 0..255 }) return false
        return when {
            octets[0] == 127 -> true
            octets[0] == 10 -> true
            octets[0] == 192 && octets[1] == 168 -> true
            octets[0] == 172 && octets[1] in 16..31 -> true
            octets[0] == 169 && octets[1] == 254 -> true
            octets[0] == 100 && octets[1] in 64..127 -> true // Tailscale / CGNAT range
            else -> false
        }
    }

    fun withScheme(rawEndpoint: String): String {
        val clean = rawEndpoint.trim().removeSuffix("/")
        return when {
            clean.startsWith("https://", ignoreCase = true) -> clean
            clean.startsWith("http://", ignoreCase = true) ->
                if (isLocalHost(clean)) clean else "https://${clean.removePrefixIgnoreCase("http://") }"
            isLocalHost(clean) -> "http://$clean"
            else -> "https://$clean"
        }
    }

    private fun String.removePrefixIgnoreCase(prefix: String): String =
        if (startsWith(prefix, ignoreCase = true)) drop(prefix.length) else this

    fun cleanWordPressRoot(rawEndpoint: String): String =
        withScheme(rawEndpoint)
            .substringBefore("?")
            .substringBefore("#")
            .substringBefore("/wp-admin")
            .substringBefore("/wp-json")
            .removeSuffix("/")

    fun normalizeRpcUrl(rawEndpoint: String, serverType: String): String {
        val clean = rawEndpoint.trim().removeSuffix("/")
        if (!serverType.equals("WORDPRESS", ignoreCase = true)) {
            return withScheme(clean)
        }
        val fullUrl = withScheme(clean)
        val cleanRoot = cleanWordPressRoot(fullUrl)
        return when {
            fullUrl.endsWith("/wp-json/mcp/v1", ignoreCase = true) -> fullUrl
            fullUrl.endsWith("/wp-json/mcp", ignoreCase = true) -> "$fullUrl/v1"
            fullUrl.contains("/wp-json/xcodes/v1", ignoreCase = true) -> {
                if (fullUrl.endsWith("/mcp") || fullUrl.endsWith("/mcp/tools")) fullUrl else "$fullUrl/mcp"
            }
            fullUrl.contains("/wp-json/mcp", ignoreCase = true) -> fullUrl
            else -> "$cleanRoot/wp-json/xcodes/v1/mcp"
        }
    }
}
