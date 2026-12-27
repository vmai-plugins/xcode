package digital.vmstudio.code.feature.connectors

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import digital.vmstudio.code.core.connectors.ConnectorResult
import digital.vmstudio.code.core.connectors.ConnectorStatus
import digital.vmstudio.code.core.ui.component.VmSecretField
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import digital.vmstudio.code.core.ui.theme.VmTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectorDetailScreen(
    connectorId: String,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ConnectorDetailViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val draftFields = remember(connectorId) { mutableStateMapOf<String, String>() }

    LaunchedEffect(connectorId) {
        viewModel.load(connectorId)
    }

    LaunchedEffect(state.fieldValues) {
        state.fieldValues.forEach { (k, v) ->
            if (!draftFields.containsKey(k) && v.isNotBlank()) {
                draftFields[k] = v
            }
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(text = state.connectorName.ifBlank { "Connector" }) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.error?.let { err ->
                ConnectorResultBanner(ConnectorResult(success = false, error = err))
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = state.connectorName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = state.description,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Category: ${state.category}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val statusText = when (state.status) {
                        ConnectorStatus.CONNECTED -> "Connected"
                        ConnectorStatus.CONNECTING -> "Connecting…"
                        ConnectorStatus.ERROR -> "Error"
                        ConnectorStatus.DISCONNECTED -> "Disconnected"
                        ConnectorStatus.NOT_CONFIGURED -> "Not configured"
                    }
                    Text(
                        text = "Status: $statusText",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = when (state.status) {
                            ConnectorStatus.CONNECTED -> VmTheme.colors.connected
                            ConnectorStatus.CONNECTING -> VmTheme.colors.connecting
                            ConnectorStatus.ERROR -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (state.capabilities.isNotEmpty()) {
                        Text(
                            text = "Capabilities: ${state.capabilities.joinToString(", ")}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.googleAccountEmail?.let {
                        Text(
                            text = "Google account: $it",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.chatSyncState?.let {
                        val syncText = "Chat sync: $it"
                        if (!state.chatSyncDetail.isNullOrBlank()) {
                            Text(
                                text = "$syncText — ${state.chatSyncDetail}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                text = syncText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if ((connectorId == "google-drive" || connectorId == "vm-hub") && !state.isSyncingChatNow) {
                Button(
                    onClick = { viewModel.syncChatHistoryNow() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = "Sync chat history now")
                }
            }

            state.primaryOAuthLabel?.let { oauthLabel ->
                Button(
                    onClick = {
                        viewModel.startOneClickOAuth { url -> openOAuthBrowser(context, url) }
                    },
                    enabled = !state.isConfiguring && !state.isTesting && (state.githubPendingCode == null),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (state.githubPendingCode != null && state.status == ConnectorStatus.CONNECTING) {
                            "Waiting for browser…"
                        } else {
                            oauthLabel
                        },
                    )
                }
            }

            if (connectorId == "github" &&
                state.status == ConnectorStatus.CONNECTING &&
                state.githubPendingCode != null
            ) {
                @Suppress("DEPRECATION")
                val clipboard = LocalClipboardManager.current
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "One-Time GitHub Code: ${state.githubPendingCode}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "If GitHub asks for the device code in your browser, paste or enter it above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.githubPendingCode?.let { pendingCode ->
                                OutlinedButton(
                                    onClick = { clipboard.setText(AnnotatedString(pendingCode)) },
                                ) {
                                    Text("Copy Code")
                                }
                            }
                            state.githubVerificationUrl?.let { url ->
                                OutlinedButton(onClick = { openOAuthBrowser(context, url) }) {
                                    Text("Reopen Browser")
                                }
                            }
                            TextButton(onClick = { viewModel.cancelGitHubAuth() }) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }

            if (connectorId == "vm-hub") {
                Button(
                    onClick = { viewModel.syncHubProjects() },
                    enabled = !state.isSyncingHub,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isSyncingHub) "Syncing X-Brain…" else "Sync Workspaces & Tasks")
                }
            }

            state.testResult?.let { testRes ->
                ConnectorResultBanner(testRes)
            }
            state.configResult?.let { configRes ->
                ConnectorResultBanner(configRes)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { viewModel.testConnection() },
                    enabled = !state.isTesting && !state.isConfiguring,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (state.isTesting) "Testing…" else "Test Connection")
                }

                OutlinedButton(
                    onClick = { viewModel.disconnect() },
                    enabled = state.status == ConnectorStatus.CONNECTED && !state.isConfiguring && !state.isTesting,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Disconnect")
                }
            }

            if (connectorId == "mcp") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "1-Tap MCP Presets",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Tap a preset to pre-fill the server form below, then save.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                Triple("Context7 Docs", "https://mcp.context7.com/mcp", "STREAMABLE_HTTP"),
                                Triple("GitHub MCP", "https://api.githubcopilot.com/mcp/", "STREAMABLE_HTTP"),
                                Triple("Cloudflare", "https://bindings.mcp.cloudflare.com/mcp", "STREAMABLE_HTTP"),
                                Triple("WordPress", "https://your-site.com/wp-json/mcp/v1/sse", "WORDPRESS"),
                                Triple("Fetch / Web", "https://remote.mcpservers.org/fetch/mcp", "STREAMABLE_HTTP"),
                            ).forEach { (presetName, presetUrl, presetType) ->
                                OutlinedButton(
                                    onClick = {
                                        draftFields["name"] = presetName
                                        draftFields["endpoint"] = presetUrl
                                        draftFields["serverType"] = presetType
                                    },
                                ) {
                                    Text(presetName, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }

            if (connectorId == "mcp" && state.mcpServers.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Configured MCP Servers",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        state.mcpServers.forEach { server ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = server.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = buildString {
                                                append(server.serverType.uppercase())
                                                if (server.hasAuthCredential) append(" · ENCRYPTED")
                                                append(" · ")
                                                append(server.endpointUrl)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = { viewModel.testMcpServer(server) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = "Test MCP server")
                                    }
                                    Switch(
                                        checked = server.isEnabled,
                                        onCheckedChange = { enabled -> viewModel.toggleMcpServer(server.id, enabled) },
                                    )
                                    IconButton(
                                        onClick = { viewModel.deleteMcpServer(server.id) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "Delete MCP server",
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (state.configFields.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = if (state.primaryOAuthLabel != null) "Advanced / Manual Configuration" else "Configuration",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        state.configFields.forEach { field ->
                            val currentVal = draftFields[field.key] ?: field.defaultValue
                            if (field.isSecret) {
                                VmSecretField(
                                    value = currentVal,
                                    onValueChange = { draftFields[field.key] = it },
                                    label = field.label,
                                    showPasteButton = true,
                                )
                            } else {
                                OutlinedTextField(
                                    value = currentVal,
                                    onValueChange = { draftFields[field.key] = it },
                                    label = { Text(field.label) },
                                    placeholder = {
                                        if (field.placeholder.isNotBlank()) Text(field.placeholder)
                                    },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                        Button(
                            onClick = { viewModel.configure(draftFields.toMap()) },
                            enabled = !state.isConfiguring,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Spacer(Modifier.width(4.dp))
                            Text(if (state.isConfiguring) "Saving…" else "Save & Connect")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectorResultBanner(result: ConnectorResult) {
    val containerColor = if (result.success) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = if (result.success) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = result.message ?: result.error ?: if (result.success) "Success" else "Operation failed",
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
            )
            val errorText = result.error
            if (result.message != null && errorText != null) {
                Text(
                    text = errorText,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                )
            }
        }
    }
}
