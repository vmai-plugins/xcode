package digital.vmstudio.code.core.ai.mcp

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.vmCatching
import digital.vmstudio.code.core.network.json.VmLenientJsonWithDefaults
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class McpManager @Inject constructor(
    private val preferencesRepository: UserPreferencesRepository,
    private val mcpClient: McpClient,
    private val credentialStore: SecureCredentialStore,
) {
    private data class CachedTools(
        val fetchedAtMillis: Long,
        val tools: List<McpToolDefinition>,
    )

    private val json = VmLenientJsonWithDefaults
    private val toolsCache = ConcurrentHashMap<String, CachedTools>()

    val servers: Flow<List<McpServerConfig>> = preferencesRepository.preferences.map { prefs ->
        parseServers(prefs.mcpServersJson)
    }

    suspend fun getServers(): List<McpServerConfig> {
        val prefs = preferencesRepository.preferences.first()
        return parseServers(prefs.mcpServersJson)
    }

    suspend fun getEnabledServers(projectPath: String? = null): List<McpServerConfig> {
        return getServers().filter { server ->
            server.isEnabled && (
                server.projectPath.isNullOrBlank() ||
                    projectPath.isNullOrBlank() ||
                    server.projectPath.trim() == projectPath.trim()
            )
        }
    }

    suspend fun addOrUpdateServer(config: McpServerConfig): VmResult<Unit> = vmCatching {
        val current = getServers().toMutableList()
        val existing = current.firstOrNull { it.id == config.id }
        val rawNewKey = config.apiKey?.trim()?.takeIf { it.isNotBlank() }

        val sanitizedConfig = if (rawNewKey != null) {
            val secret = Secret.of(rawNewKey)
            val stored = try {
                credentialStore.put(
                    type = SecretType.GENERIC,
                    label = "MCP: ${config.name}",
                    secret = secret,
                )
            } finally {
                secret.wipe()
            }
            when (stored) {
                is VmResult.Success -> {
                    existing?.apiKeyCredentialId?.takeIf { it != stored.value.id }?.let { oldId ->
                        runCatching { credentialStore.delete(oldId) }
                    }
                    config.copy(apiKey = null, apiKeyCredentialId = stored.value.id)
                }
                is VmResult.Failure -> config
            }
        } else {
            config.copy(
                apiKey = null,
                apiKeyCredentialId = config.apiKeyCredentialId ?: existing?.apiKeyCredentialId,
            )
        }

        val index = current.indexOfFirst { it.id == sanitizedConfig.id }
        if (index >= 0) {
            current[index] = sanitizedConfig
        } else {
            current.add(sanitizedConfig)
        }
        toolsCache.remove(sanitizedConfig.id)
        preferencesRepository.setMcpServersJson(json.encodeToString(current))
    }

    suspend fun removeServer(id: String): VmResult<Unit> = vmCatching {
        val all = getServers()
        all.firstOrNull { it.id == id }?.apiKeyCredentialId?.let { credId ->
            runCatching { credentialStore.delete(credId) }
        }
        toolsCache.remove(id)
        val current = all.filterNot { it.id == id }
        preferencesRepository.setMcpServersJson(json.encodeToString(current))
    }

    suspend fun toggleServer(id: String, enabled: Boolean): VmResult<Unit> = vmCatching {
        toolsCache.remove(id)
        val current = getServers().map {
            if (it.id == id) it.copy(isEnabled = enabled) else it
        }
        preferencesRepository.setMcpServersJson(json.encodeToString(current))
    }

    suspend fun testServer(server: McpServerConfig): VmResult<List<McpToolDefinition>> {
        toolsCache.remove(server.id)
        val key = resolveApiKey(server)
        return mcpClient.listTools(server, key).also { result ->
            if (result is VmResult.Success) {
                toolsCache[server.id] = CachedTools(System.currentTimeMillis(), result.value)
            }
        }
    }

    suspend fun listAllTools(projectPath: String? = null): Map<McpServerConfig, List<McpToolDefinition>> {
        val enabled = getEnabledServers(projectPath)
        if (enabled.isEmpty()) return emptyMap()
        return coroutineScope {
            enabled.map { server ->
                async {
                    val tools = when (val toolsResult = listToolsCached(server)) {
                        is VmResult.Success -> toolsResult.value
                        is VmResult.Failure -> emptyList()
                    }
                    server to tools
                }
            }.awaitAll().toMap()
        }
    }

    private suspend fun listToolsCached(server: McpServerConfig): VmResult<List<McpToolDefinition>> {
        val cached = toolsCache[server.id]
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMillis < TOOLS_CACHE_TTL_MS) {
            return VmResult.Success(cached.tools)
        }
        val key = resolveApiKey(server)
        return mcpClient.listTools(server, key).also { result ->
            if (result is VmResult.Success) {
                toolsCache[server.id] = CachedTools(System.currentTimeMillis(), result.value)
            }
        }
    }

    private suspend fun resolveApiKey(server: McpServerConfig): String? {
        val credId = server.apiKeyCredentialId?.takeIf { it.isNotBlank() }
        if (credId != null) {
            when (val res = credentialStore.read(credId)) {
                is VmResult.Success -> {
                    val value = res.value.useAsString { it }
                    res.value.wipe()
                    if (value.isNotBlank()) return value
                }
                is VmResult.Failure -> Unit
            }
        }
        return server.apiKey?.trim()?.takeIf { it.isNotBlank() }
    }

    suspend fun executeMcpTool(
        serverNameOrId: String?,
        toolName: String,
        arguments: JsonObject,
        projectPath: String? = null,
    ): VmResult<String> {
        val enabled = getEnabledServers(projectPath)
        if (enabled.isEmpty()) {
            return VmResult.Failure(
                VmError.Validation(
                    summary = "No active MCP servers",
                    reason = "No Model Context Protocol servers are configured or enabled in Settings > Connectors > MCP.",
                    suggestedAction = "Configure an MCP server or enable an existing one under Settings > Connectors.",
                ),
            )
        }

        val targetServer = if (!serverNameOrId.isNullOrBlank()) {
            val query = serverNameOrId.trim()
            enabled.firstOrNull {
                it.id == query ||
                    it.name.equals(query, ignoreCase = true) ||
                    it.name.contains(query, ignoreCase = true) ||
                    query.contains(it.name, ignoreCase = true) ||
                    it.endpointUrl.contains(query, ignoreCase = true)
            } ?: return VmResult.Failure(
                VmError.NotFound(
                    summary = "MCP server not found",
                    reason = "Could not find an active MCP server matching \"$serverNameOrId\". Available servers: ${enabled.joinToString { it.name }}",
                    suggestedAction = "Check your configured MCP servers in Settings > Connectors.",
                ),
            )
        } else if (enabled.size == 1) {
            enabled.first()
        } else {
            // If multiple servers are enabled and no server was specified, find which server advertises this tool
            val matching = enabled.firstOrNull { server ->
                when (val toolsResult = listToolsCached(server)) {
                    is VmResult.Success -> toolsResult.value.any { it.name.equals(toolName, ignoreCase = true) }
                    is VmResult.Failure -> false
                }
            }
            matching ?: enabled.first()
        }

        return mcpClient.callTool(targetServer, toolName, arguments, resolveApiKey(targetServer))
    }

    suspend fun readMcpResource(
        serverNameOrId: String?,
        uri: String,
        projectPath: String? = null,
    ): VmResult<String> {
        val enabled = getEnabledServers(projectPath)
        if (enabled.isEmpty()) {
            return VmResult.Failure(
                VmError.Validation(
                    summary = "No active MCP servers",
                    reason = "No Model Context Protocol servers are configured or enabled.",
                    suggestedAction = "Configure an MCP server in Settings > Connectors.",
                ),
            )
        }

        val targetServer = if (!serverNameOrId.isNullOrBlank()) {
            enabled.firstOrNull { it.id == serverNameOrId || it.name.equals(serverNameOrId, ignoreCase = true) }
                ?: enabled.first()
        } else {
            enabled.first()
        }

        return mcpClient.readResource(targetServer, uri, resolveApiKey(targetServer))
    }

    fun createFromCurated(
        curated: CuratedConnector,
        apiKey: String? = null,
        endpointUrl: String? = null,
        projectPath: String? = null,
    ): McpServerConfig {
        return McpServerConfig(
            id = UUID.randomUUID().toString(),
            name = curated.name,
            endpointUrl = endpointUrl?.trim()?.ifBlank { curated.defaultEndpointUrl } ?: curated.defaultEndpointUrl,
            apiKey = apiKey?.trim(),
            isEnabled = true,
            serverType = curated.serverType,
            projectPath = projectPath?.trim(),
            description = curated.description,
        )
    }

    fun createWordPressPreset(
        siteUrl: String,
        name: String = "WordPress Site",
        apiKey: String? = null,
        projectPath: String? = null,
    ): McpServerConfig {
        val cleanRoot = McpEndpointNormalizer.cleanWordPressRoot(siteUrl)
        val hostName = cleanRoot.removePrefix("https://").removePrefix("http://")
            .substringBefore("/").substringBefore(":")
        val effectiveName = if (name.isNotBlank() && name != "WordPress Site") name else if (hostName.isNotBlank()) hostName else "WordPress Site"

        val endpoint = McpEndpointNormalizer.normalizeRpcUrl(siteUrl, "WORDPRESS")
        val effectiveApiKey = apiKey?.trim()?.takeIf { it.isNotBlank() }

        return McpServerConfig(
            id = UUID.randomUUID().toString(),
            name = effectiveName,
            endpointUrl = endpoint,
            apiKey = effectiveApiKey,
            isEnabled = true,
            serverType = "WORDPRESS",
            projectPath = projectPath?.trim(),
            description = "WordPress MCP bridge for posts, pages, themes, plugins, and database operations.",
        )
    }

    private companion object {
        const val TOOLS_CACHE_TTL_MS = 5 * 60_000L
    }

    private fun parseServers(rawJson: String?): List<McpServerConfig> {
        if (rawJson.isNullOrBlank() || rawJson.trim() == "[]") return emptyList()
        return try {
            json.decodeFromString<List<McpServerConfig>>(rawJson)
        } catch (_: Exception) {
            emptyList()
        }
    }
}
