package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.ai.mcp.McpManager
import digital.vmstudio.code.core.ai.mcp.McpServerConfig
import digital.vmstudio.code.core.common.error.displayText
import digital.vmstudio.code.core.common.result.VmResult
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connector adapter for MCP (Model Context Protocol) servers.
 *
 * Exposes each configured MCP server as a connector so the connectors screen
 * can test and enumerate MCP endpoints generically.
 *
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
        description = "Connect Model Context Protocol tools over Streamable HTTP, HTTP, SSE, or WordPress.",
        capabilities = setOf(ConnectorCapability.TEST_CONNECTION, ConnectorCapability.LIST_FILES),
        requiresConfiguration = true,
        configFields = listOf(
            ConnectorFieldSpec("name", "Server Name", "e.g. WordPress MCP", required = true),
            ConnectorFieldSpec("endpoint", "Endpoint URL", "https://example.com/mcp", required = true),
            ConnectorFieldSpec("serverType", "Protocol (STREAMABLE_HTTP / HTTP / WORDPRESS)", "STREAMABLE_HTTP", defaultValue = "STREAMABLE_HTTP", required = false),
            ConnectorFieldSpec("apiKey", "Bearer Token / API Key", "Stored securely", isSecret = true, required = false),
            ConnectorFieldSpec("projectPath", "Project Scope", "Leave blank for all projects", required = false),
        ),
    )

    override val status: ConnectorStatus
        get() = cachedStatus

    override suspend fun status(): ConnectorStatus {
        val servers = mcpManager.getServers()
        val status = when {
            servers.isEmpty() -> ConnectorStatus.NOT_CONFIGURED
            servers.none { it.isEnabled } -> ConnectorStatus.DISCONNECTED
            else -> cachedStatus.takeIf { it == ConnectorStatus.CONNECTED || it == ConnectorStatus.ERROR }
                ?: ConnectorStatus.DISCONNECTED
        }
        cachedStatus = status
        return status
    }

    override suspend fun testConnection(): ConnectorResult {
        val servers = mcpManager.getServers()
        if (servers.isEmpty()) {
            cachedStatus = ConnectorStatus.NOT_CONFIGURED
            return ConnectorResult(false, error = "No MCP servers configured")
        }
        val enabled = servers.filter { it.isEnabled }
        if (enabled.isEmpty()) {
            cachedStatus = ConnectorStatus.DISCONNECTED
            return ConnectorResult(false, error = "No MCP servers enabled")
        }

        var reachable = 0
        var toolCount = 0
        var lastError: String? = null
        for (server in enabled) {
            when (val result = mcpManager.testServer(server)) {
                is VmResult.Success -> { reachable++; toolCount += result.value.size }
                is VmResult.Failure -> lastError = result.error.displayText()
            }
        }
        cachedStatus = if (reachable > 0) ConnectorStatus.CONNECTED else ConnectorStatus.ERROR
        return ConnectorResult(
            success = reachable == enabled.size,
            message = "$reachable of ${enabled.size} MCP server(s) reachable ($toolCount tool(s))",
            error = if (reachable == enabled.size) null else lastError ?: "${enabled.size - reachable} server(s) failed",
        )
    }

    override suspend fun configure(settings: Map<String, String>): ConnectorResult {
        val endpoint = settings["endpoint"]?.trim()?.takeIf(String::isNotBlank)
            ?: return ConnectorResult(false, error = "MCP endpoint URL is required")
        val existing = mcpManager.getServers()
        val matched = settings["id"]?.trim()?.takeIf(String::isNotBlank)
            ?.let { id -> existing.firstOrNull { it.id == id } }
            ?: existing.firstOrNull { it.endpointUrl.equals(endpoint, ignoreCase = true) }
        val normalizedType = settings["serverType"]?.trim()?.uppercase()?.takeIf {
            it in SUPPORTED_SERVER_TYPES
        } ?: matched?.serverType ?: "STREAMABLE_HTTP"
        val apiKey = settings["apiKey"]?.trim()?.takeIf(String::isNotBlank)
        val config = McpServerConfig(
            id = matched?.id ?: java.util.UUID.randomUUID().toString(),
            name = settings["name"]?.trim()?.takeIf(String::isNotBlank) ?: matched?.name ?: "MCP Server",
            endpointUrl = endpoint,
            serverType = normalizedType,
            apiKey = apiKey,
            apiKeyCredentialId = if (apiKey == null) matched?.apiKeyCredentialId else null,
            projectPath = settings["projectPath"]?.trim()?.takeIf(String::isNotBlank),
            isEnabled = true,
        )
        return when (val result = mcpManager.addOrUpdateServer(config)) {
            is VmResult.Success -> {
                cachedStatus = ConnectorStatus.DISCONNECTED
                ConnectorResult(true, "MCP server '${config.name}' saved. Test the connection to verify it.")
            }
            is VmResult.Failure -> {
                cachedStatus = ConnectorStatus.ERROR
                ConnectorResult(false, error = result.error.displayText())
            }
        }
    }

    override suspend fun disconnect(): ConnectorResult {
        val enabled = mcpManager.getServers().filter { it.isEnabled }
        var disabledCount = 0
        enabled.forEach { if (mcpManager.toggleServer(it.id, false) is VmResult.Success) disabledCount++ }
        cachedStatus = if (disabledCount == enabled.size) ConnectorStatus.DISCONNECTED else ConnectorStatus.ERROR
        return ConnectorResult(
            success = disabledCount == enabled.size,
            message = "$disabledCount MCP server(s) disabled",
        )
    }

    private companion object {
        val SUPPORTED_SERVER_TYPES = setOf("STREAMABLE_HTTP", "HTTP", "WORDPRESS")
    }
}
