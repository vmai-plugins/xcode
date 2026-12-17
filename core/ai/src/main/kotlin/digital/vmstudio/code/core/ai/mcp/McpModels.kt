package digital.vmstudio.code.core.ai.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * Configuration for an external Model Context Protocol (MCP) server.
 * Supports Streamable HTTP (`STREAMABLE_HTTP`), HTTP JSON-RPC, WordPress REST MCP bridge, and SSE endpoints.
 */
@Serializable
data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val endpointUrl: String,
    val apiKey: String? = null,
    val apiKeyCredentialId: String? = null,
    val isEnabled: Boolean = true,
    val serverType: String = "HTTP", // "HTTP", "STREAMABLE_HTTP", "WORDPRESS", "SSE"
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
        return raw.startsWith("localhost", ignoreCase = true) ||
            raw.startsWith("127.0.0.1") ||
            raw.startsWith("10.0.2.2") ||
            raw.startsWith("192.168.") ||
            raw.startsWith("10.")
    }

    fun withScheme(rawEndpoint: String): String {
        val clean = rawEndpoint.trim().removeSuffix("/")
        return when {
            clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true) -> clean
            isLocalHost(clean) -> "http://$clean"
            else -> "https://$clean"
        }
    }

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

fun McpServerConfig.isAvailableIn(workspacePath: String?): Boolean {
    if (!isEnabled) return false
    val scope = projectPath?.trim()?.takeIf { it.isNotEmpty() }
    if (scope == null) return true
    val workspace = workspacePath?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    return scope.trimEnd('/') == workspace.trimEnd('/')
}
