package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.ai.mcp.McpManager
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.ai.mcp.McpToolDefinition
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for MCP (Model Context Protocol) servers.
 *
 * Exposes each configured MCP server as a connector so the connectors screen
 * can test and enumerate MCP endpoints generically.
 */
@Singleton
class McpConnector @Inject constructor(
    private val mcpManager: McpManager,
    private val preferencesRepository: UserPreferencesRepository,
    private val json: Json,
) : Connector {

    override val info = ConnectorInfo(
        id = "mcp",
        name = "MCP Servers",
        category = ConnectorCategory.DEV_TOOLS,
        description = "Model Context Protocol servers for AI tool access.",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.LIST_FILES),
        requiresConfiguration = true,
    )

    override val status: ConnectorStatus
        get() = when {
            mcpManager.getServers().firstOrNull { it.isEnabled } != null ->
                ConnectorStatus.CONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }

    override suspend fun status(): ConnectorStatus = this.status

    override suspend fun testConnection(): ConnectorResult {
        val servers = mcpManager.getServers()
        if (servers.isEmpty()) {
            return ConnectorResult(false, null, "No MCP servers configured")
        }
        val enabled = servers.filter { it.isEnabled }
        if (enabled.isEmpty()) {
            return ConnectorResult(false, null, "No MCP servers enabled")
        }
        var tested = 0
        var ok = 0
        for (server in enabled) {
            tested++
            when (val res = mcpManager.testServer(server)) {
                is VmResult.Success -> ok++
                is VmResult.Failure -> Unit
            }
        }
        return ConnectorResult(
            success = ok == tested,
            message = "$ok of $tested MCP server(s) reachable",
            error = if (ok == tested) null else "$tested - $ok server(s) failed",
        )
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val id = settings["id"]?.trim()?.takeIf { it.isNotBlank() } ?: java.util.UUID.randomUUID().toString()
        val name = settings["name"]?.trim()?.takeIf { it.isNotBlank() } ?: "MCP Server $id"
        val endpoint = settings["endpoint"]?.trim()?.takeIf { it.isNotBlank() }
        val apiKey = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        val projectPath = settings["projectPath"]?.trim().takeIf { it.isNotBlank() }
        if (endpoint == null) {
            return ConnectorResult(false, null, "MCP endpoint URL is required")
        }
        val config = McpServerConfig(
            id = id,
            name = name,
            endpointUrl = endpoint,
            serverType = "HTTP",
            apiKey = apiKey,
            projectPath = projectPath,
            isEnabled = true,
        )
        return when (val res = mcpManager.addOrUpdateServer(config)) {
            is VmResult.Success -> ConnectorResult(true, "MCP server '$name' added")
            is VmResult.Failure -> ConnectorResult(false, null, res.error.summary ?: "Could not add MCP server")
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val servers = mcpManager.getServers()
        var disconnected = 0
        for (server in servers) {
            if (server.isEnabled) {
                when (val res = mcpManager.toggleServer(server.id, false)) {
                    is VmResult.Success -> disconnected++
                    is VmResult.Failure -> Unit
                }
            }
        }
        return ConnectorResult(
            success = disconnected == servers.count { it.isEnabled },
            message = "$disconnected MCP server(s) disabled",
        )
    }
}
