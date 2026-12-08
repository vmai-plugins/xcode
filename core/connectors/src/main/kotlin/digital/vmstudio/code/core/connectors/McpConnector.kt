package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.ai.mcp.McpManager
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.result.VmResult
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for MCP (Model Context Protocol) servers.
 */
@Singleton
class McpConnector @Inject constructor(
    private val mcpManager: McpManager,
) : Connector {

    @Volatile
    private var cachedStatus: ConnectorStatus = ConnectorStatus.NOT_CONFIGURED

    override val info = ConnectorInfo(
        id = "mcp",
        name = "MCP Servers",
        category = ConnectorCategory.DEV_TOOLS,
        description = "Connect Model Context Protocol tools (Streamable HTTP, HTTP, SSE, WordPress).",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.LIST_FILES),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec(
                key = "name",
                label = "Server Name",
                placeholder = "e.g. WordPress MCP or Local Bridge",
                isSecret = false,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "endpoint",
                label = "Endpoint URL",
                placeholder = "https://example.com/mcp",
                isSecret = false,
                required = true,
            ),
            ConnectorFieldSpec(
                key = "serverType",
                label = "Protocol (STREAMABLE_HTTP / HTTP / WORDPRESS / SSE)",
                placeholder = "STREAMABLE_HTTP",
                isSecret = false,
                defaultValue = "STREAMABLE_HTTP",
                required = false,
            ),
            ConnectorFieldSpec(
                key = "apiKey",
                label = "Bearer Token / API Key (optional)",
                placeholder = "Stored encrypted",
                isSecret = true,
                required = false,
            ),
            ConnectorFieldSpec(
                key = "projectPath",
                label = "Project Scope (optional)",
                placeholder = "Leave blank for all projects",
                isSecret = false,
                required = false,
            ),
        ),
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val servers = mcpManager.getServers()
        val next = when {
            servers.any { it.isEnabled } -> ConnectorStatus.CONNECTED
            servers.isNotEmpty() -> ConnectorStatus.DISCONNECTED
            else -> ConnectorStatus.NOT_CONFIGURED
        }
        cachedStatus = next
        return next
    }

    override suspend fun testConnection(): ConnectorResult {
        val servers = mcpManager.getServers()
        if (servers.isEmpty()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, null, "No MCP servers configured")
        }
        val enabled = servers.filter { it.isEnabled }
        if (enabled.isEmpty()) {
            cachedStatus = ConnectorStatus.DISCONNECTED
            return ConnectorResult(false, null, "No MCP servers enabled")
        }
        var ok = 0
        var totalTools = 0
        var lastError: String? = null
        for (server in enabled) {
            when (val res = mcpManager.testServer(server)) {
                is VmResult.Success -> {
                    ok++
                    totalTools += res.value.size
                }
                is VmResult.Failure -> {
                    lastError = res.error.displayText()
                }
            }
        }
        cachedStatus = if (ok > 0) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR
        return ConnectorResult(
            success = ok == enabled.size,
            message = "$ok of ${enabled.size} MCP server(s) reachable ($totalTools tool(s))",
            error = if (ok == enabled.size) null else lastError ?: "${enabled.size - ok} server(s) failed",
        )
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val endpoint = settings["endpoint"]?.trim()?.takeIf { it.isNotBlank() }
            ?: return ConnectorResult(false, null, "MCP endpoint URL is required")
        val existingServers = mcpManager.getServers()
        val matchingExisting = settings["id"]?.trim()?.takeIf { it.isNotBlank() }
            ?.let { targetId -> existingServers.firstOrNull { it.id == targetId } }
            ?: existingServers.firstOrNull { it.endpointUrl.equals(endpoint, ignoreCase = true) }

        val id = matchingExisting?.id ?: java.util.UUID.randomUUID().toString()
        val name = settings["name"]?.trim()?.takeIf { it.isNotBlank() }
            ?: matchingExisting?.name
            ?: "MCP Server"
        val apiKey = settings["apiKey"]?.trim()?.takeIf { it.isNotBlank() }
        val projectPath = settings["projectPath"]?.trim()?.takeIf { it.isNotBlank() }
        val serverType = settings["serverType"]?.trim()?.uppercase()?.takeIf {
            it in setOf("STREAMABLE_HTTP", "HTTP", "WORDPRESS", "SSE")
        } ?: matchingExisting?.serverType ?: "STREAMABLE_HTTP"

        val config = McpServerConfig(
            id = id,
            name = name,
            endpointUrl = endpoint,
            serverType = serverType,
            apiKey = apiKey,
            apiKeyCredentialId = if (apiKey == null) matchingExisting?.apiKeyCredentialId else null,
            projectPath = projectPath,
            isEnabled = true,
        )
        return when (val res = mcpManager.addOrUpdateServer(config)) {
            is VmResult.Success -> {
                cachedStatus = ConnectorStatus.CONNECTED
                ConnectorResult(true, "MCP server '$name' saved ($serverType)")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, null, res.error.displayText())
            }
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val enabledServers = mcpManager.getServers().filter { it.isEnabled }
        var disabled = 0
        for (server in enabledServers) {
            if (mcpManager.toggleServer(server.id, false) is VmResult.Success) {
                disabled++
            }
        }
        cachedStatus = if (enabledServers.isEmpty()) status() else ConnectorStatus.DISCONNECTED
        return ConnectorResult(
            success = disabled == enabledServers.size,
            message = "$disabled MCP server(s) disabled",
        )
    }
}
