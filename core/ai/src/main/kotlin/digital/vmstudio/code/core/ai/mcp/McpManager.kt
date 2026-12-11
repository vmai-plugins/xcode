package digital.vmstudio.code.core.ai.mcp

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.error.displayText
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val configMutex = Mutex()

    val servers: Flow<List<McpServerConfig>> = preferencesRepository.preferences.map { prefs ->
        parseServers(prefs.mcpServersJson)
    }

    suspend fun getServers(): List<McpServerConfig> {
        val prefs = preferencesRepository.preferences.first()
        return parseServers(prefs.mcpServersJson)
    }

    suspend fun getEnabledServers(projectPath: String? = null): List<McpServerConfig> {
        fun normalizePath(path: String?) = path?.trim()?.replace('\\', '/')?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val requestedPath = normalizePath(projectPath)
        return getServers().filter { server ->
            val scopedPath = normalizePath(server.projectPath)
            server.isEnabled && (scopedPath == null || requestedPath == scopedPath ||
                requestedPath?.startsWith("$scopedPath/") == true)
        }
    }

    suspend fun addOrUpdateServer(config: McpServerConfig): VmResult<Unit> = configMutex.withLock { vmCatching {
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
                is VmResult.Failure -> error(
                    "Could not securely store the MCP credential: ${stored.error.displayText()}",
                )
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
    } }

    suspend fun removeServer(id: String): VmResult<Unit> = configMutex.withLock {
        val all = getServers()
        val credentialId = all.firstOrNull { it.id == id }?.apiKeyCredentialId
        if (credentialId != null) {
            when (val deleted = credentialStore.delete(credentialId)) {
                is VmResult.Failure -> return@withLock deleted
                is VmResult.Success -> Unit
            }
        }
        vmCatching {
            toolsCache.remove(id)
            val current = all.filterNot { it.id == id }
            preferencesRepository.setMcpServersJson(json.encodeToString(current))
        }
    }

    suspend fun toggleServer(id: String, enabled: Boolean): VmResult<Unit> = configMutex.withLock { vmCatching {
        toolsCache.remove(id)
        val current = getServers().map {
            if (it.id == id) it.copy(isEnabled = enabled) else it
        }
        preferencesRepository.setMcpServersJson(json.encodeToString(current))
    } }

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
                    val value = try {
                        res.value.useAsString { it }
                    } finally {
                        res.value.wipe()
                    }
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
            matching ?: return VmResult.Failure(
                VmError.NotFound(
                    summary = "MCP tool not found",
                    reason = "No active server advertises a tool named '$toolName'.",
                    suggestedAction = "Check the tool name and run a fresh MCP connection test.",
                ),
            )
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
                ?: return VmResult.Failure(
                    VmError.NotFound(
                        summary = "MCP server not found",
                        reason = "No active server matches '$serverNameOrId'.",
                        suggestedAction = "Check the server name in Settings > Connectors > MCP.",
                    ),
                )
        } else if (enabled.size == 1) {
            enabled.first()
        } else {
            val matching = enabled.firstOrNull { server ->
                when (val result = mcpClient.listResources(server, resolveApiKey(server))) {
                    is VmResult.Success -> result.value.any { it.uri == uri }
                    is VmResult.Failure -> false
                }
            }
            matching ?: return VmResult.Failure(
                VmError.NotFound(
                    summary = "MCP resource not found",
                    reason = "No active server advertises resource '$uri'.",
                    suggestedAction = "Specify the target server or check its resources/list result.",
                ),
            )
        }

        return mcpClient.readResource(targetServer, uri, resolveApiKey(targetServer))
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
