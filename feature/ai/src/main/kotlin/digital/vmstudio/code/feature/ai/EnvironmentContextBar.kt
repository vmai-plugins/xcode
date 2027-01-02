package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.ai.computeruse.normalizeWorkerFingerprint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import digital.vmstudio.code.core.common.format.PhoneVpsConfig
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import digital.vmstudio.code.core.project.ClusterNode
import digital.vmstudio.code.core.project.NodePhoneReachability
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ui.theme.VmTheme

internal data class ServerTargetVisual(
    val tag: String,
    val color: Color,
    val icon: ImageVector,
)

internal fun ChatServerOption?.toTargetVisual(): ServerTargetVisual {
    if (this == null) {
        return ServerTargetVisual("CLOUD", Color(0xFF8B5CF6), Icons.Default.Cloud)
    }
    if (RemoteFileSystem.isLocalServer(id)) {
        return ServerTargetVisual("PHONE", Color(0xFF06B6D4), Icons.Default.Smartphone)
    }
    if (PhoneVpsConfig.isPhoneVpsHost(host)) {
        return ServerTargetVisual("TERMUX", Color(0xFF10B981), Icons.Default.Smartphone)
    }
    val isLaptopOrPc = name.contains("Laptop", ignoreCase = true) ||
        name.contains("PC", ignoreCase = true) ||
        name.contains("MSI", ignoreCase = true) ||
        name.contains("Mac", ignoreCase = true) ||
        name.contains("Workstation", ignoreCase = true) ||
        host.startsWith("192.168.")
    return if (isLaptopOrPc) {
        ServerTargetVisual("PC/LAN", Color(0xFFF59E0B), Icons.Default.Computer)
    } else {
        ServerTargetVisual("VPS", Color(0xFF38BDF8), Icons.Default.Dns)
    }
}

/**
 * Slim v2 Environment Context Bar displayed in the Chat screen.
 * Shows only active workspace/repo and execution target pills (plus live accelerators when online).
 */
@Composable
fun EnvironmentContextBar(
    workingDirectory: String,
    serverName: String?,
    githubRepoName: String?,
    clusterNodes: List<ClusterNode> = emptyList(),
    clusterReachability: Map<String, NodePhoneReachability> = emptyMap(),
    isRefreshingCluster: Boolean = false,
    xServerInfoByNode: Map<String, String> = emptyMap(),
    xServerBusyNodeId: String? = null,
    hasXServerToken: Boolean = false,
    onCheckXServerNode: (ClusterNode) -> Unit = {},
    onSetXServerRuntime: (ClusterNode, Boolean) -> Unit = { _, _ -> },
    onConnectPhoneWorker: (ClusterNode) -> Unit = {},
    onSaveXServerToken: (String, String) -> Unit = { _, _ -> },
    activeServerId: String? = null,
    canSwitchNode: Boolean = true,
    onOpenProjectPicker: () -> Unit,
    onOpenServerPicker: () -> Unit,
    onOpenConnectors: () -> Unit = {},
    onRefreshCluster: () -> Unit = {},
    onSelectClusterNode: (String) -> Unit = {},
    activeServer: ChatServerOption? = null,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    var showClusterDialog by remember { mutableStateOf(false) }

    if (showClusterDialog) {
        ClusterInfoDialog(
            nodes = clusterNodes,
            reachability = clusterReachability,
            isRefreshing = isRefreshingCluster,
            xServerInfoByNode = xServerInfoByNode,
            xServerBusyNodeId = xServerBusyNodeId,
            hasXServerToken = hasXServerToken,
            onCheckXServerNode = onCheckXServerNode,
            onSetXServerRuntime = onSetXServerRuntime,
            onConnectPhoneWorker = onConnectPhoneWorker,
            onSaveXServerToken = onSaveXServerToken,
            activeServerId = activeServerId,
            canSwitchNode = canSwitchNode,
            onDismiss = { showClusterDialog = false },
            onRefresh = onRefreshCluster,
            onSelectNode = { nodeId ->
                onSelectClusterNode(nodeId)
                showClusterDialog = false
            },
        )
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scrollState)
                .padding(horizontal = VmTheme.spacing.md, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Pill 1: Target Environment (Phone Termux / Local / PC / Cloud VPS)
            val targetVisual = activeServer?.toTargetVisual() ?: when {
                serverName == null -> ServerTargetVisual("CLOUD", Color(0xFF8B5CF6), Icons.Default.Cloud)
                serverName.contains("Phone", ignoreCase = true) || serverName.contains("Termux", ignoreCase = true) ->
                    ServerTargetVisual("TERMUX", Color(0xFF10B981), Icons.Default.Smartphone)
                else -> ServerTargetVisual("VPS", Color(0xFF38BDF8), Icons.Default.Dns)
            }
            ContextPill(
                icon = targetVisual.icon,
                label = serverName?.ifBlank { null } ?: activeServer?.name?.ifBlank { null } ?: "This Phone",
                tag = targetVisual.tag,
                accentColor = targetVisual.color,
                onClick = onOpenServerPicker,
            )

            // Pill 2: Active Workspace / GitHub Repository
            val isGitHub = !githubRepoName.isNullOrBlank() || workingDirectory.startsWith("/github/")
            val isVmHub = workingDirectory.startsWith("/vmhub/")
            val projectLabel = when {
                !githubRepoName.isNullOrBlank() -> githubRepoName
                workingDirectory.startsWith("/github/") -> workingDirectory.removePrefix("/github/").trimEnd('/')
                isVmHub -> workingDirectory.removePrefix("/vmhub/").trimEnd('/')
                workingDirectory.isNotBlank() && workingDirectory != "/" ->
                    workingDirectory.trimEnd('/').substringAfterLast('/')
                else -> "General workspace"
            }
            val (pillIcon, pillTag, pillColor) = when {
                isGitHub -> Triple(Icons.Default.Code, "REPO", Color(0xFF6366F1))
                isVmHub -> Triple(Icons.Default.AccountTree, "HUB", Color(0xFFEC4899))
                else -> Triple(Icons.Default.Folder, "DIR", MaterialTheme.colorScheme.primary)
            }
            ContextPill(
                icon = pillIcon,
                label = projectLabel,
                tag = pillTag,
                accentColor = pillColor,
                onClick = onOpenProjectPicker,
            )

            // Optional Pill 3: Live Compute Nodes
            if (clusterNodes.isNotEmpty()) {
                val onlineNodes = clusterNodes.filter { it.isOnline }
                val standbyCount = clusterNodes.count { it.isStandby }
                val bestOnline = onlineNodes.firstOrNull()
                val (nodeLabel, nodeColor) = when {
                    bestOnline != null -> {
                        val base = bestOnline.name.substringBefore(" (")
                        val countPrefix = if (onlineNodes.size > 1) "${onlineNodes.size} Online · " else ""
                        val reach = clusterReachability[bestOnline.id]
                        val ms = reach?.takeIf { it.reachable }?.latencyMs ?: bestOnline.latencyMs
                        val msSuffix = if (ms > 0) " · ${ms}ms" else ""
                        "$countPrefix$base$msSuffix" to Color(0xFF10B981)
                    }
                    standbyCount > 0 -> "$standbyCount Standby" to Color(0xFFF59E0B)
                    else -> "${clusterNodes.size} Nodes (Offline)" to Color(0xFF94A3B8)
                }
                ContextPill(
                    icon = Icons.Default.AutoAwesome,
                    label = nodeLabel,
                    tag = "NODE",
                    accentColor = nodeColor,
                    onClick = { showClusterDialog = true },
                )
            }
        }
    }
}

@Composable
private fun ClusterInfoDialog(
    nodes: List<ClusterNode>,
    reachability: Map<String, NodePhoneReachability>,
    isRefreshing: Boolean,
    xServerInfoByNode: Map<String, String>,
    xServerBusyNodeId: String?,
    hasXServerToken: Boolean,
    onCheckXServerNode: (ClusterNode) -> Unit,
    onSetXServerRuntime: (ClusterNode, Boolean) -> Unit,
    onConnectPhoneWorker: (ClusterNode) -> Unit,
    onSaveXServerToken: (String, String) -> Unit,
    activeServerId: String?,
    canSwitchNode: Boolean,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSelectNode: (String) -> Unit,
) {
    val onlineCount = nodes.count { it.isOnline }
    val standbyCount = nodes.count { it.isStandby }
    val offlineCount = (nodes.size - onlineCount - standbyCount).coerceAtLeast(0)
    var fingerprint by remember { mutableStateOf("") }
    var replacePairing by remember(hasXServerToken) { mutableStateOf(false) }
    var xServerTokenInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = Color(0xFF10B981),
                    )
                    Text("Connections")
                }
                if (nodes.isNotEmpty()) {
                    Text(
                        text = "Hub: $onlineCount online · $standbyCount standby · $offlineCount offline",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Direct worker pairing", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(
                    when {
                        replacePairing -> "The current pairing stays in use until you save a replacement."
                        hasXServerToken -> "Pairing saved. Check the worker below to test the direct connection."
                        else -> "Not paired. Copy the token and certificate fingerprint from X-Server on the worker."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (hasXServerToken && !replacePairing) {
                    TextButton(onClick = { replacePairing = true }) { Text("Replace worker pairing") }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedTextField(
                            value = xServerTokenInput,
                            onValueChange = { xServerTokenInput = it },
                            label = { Text("X-Server pairing token") },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("Compare all 64 hex digits with the certificate shown on the worker. If they differ, do not save.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(
                            value = fingerprint,
                            onValueChange = { fingerprint = it },
                            label = { Text("SHA-256 fingerprint") },
                            supportingText = {
                                if (fingerprint.isNotEmpty() && normalizeWorkerFingerprint(fingerprint) == null) {
                                    Text("Enter a complete fingerprint with 64 hex digits.")
                                }
                            },
                            isError = fingerprint.isNotEmpty() && normalizeWorkerFingerprint(fingerprint) == null,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        androidx.compose.material3.Button(
                            onClick = {
                                onSaveXServerToken(xServerTokenInput, fingerprint)
                                fingerprint = ""
                                replacePairing = false
                                xServerTokenInput = ""
                            },
                            enabled = xServerTokenInput.isNotBlank() && normalizeWorkerFingerprint(fingerprint) != null,
                        ) {
                            Text("Save worker pairing")
                        }
                        if (replacePairing) {
                            TextButton(onClick = {
                                fingerprint = ""
                                xServerTokenInput = ""
                                replacePairing = false
                            }) { Text("Cancel replacement") }
                        }
                    }
                }
                androidx.compose.material3.HorizontalDivider()
                Text("Hub nodes", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text("Hub presence does not confirm a direct worker connection.", style = MaterialTheme.typography.bodySmall)
                if (nodes.isEmpty()) {
                    Text(
                        "No live telemetry nodes detected. Local Phone storage and your configured SSH servers remain ready.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    nodes.forEach { node ->
                        NodeRow(
                            node = node,
                            reachability = reachability[node.id],
                            isActiveTarget = node.id == activeServerId,
                            canSwitchNode = canSwitchNode,
                            xServerInfo = xServerInfoByNode[node.id],
                            xServerBusy = xServerBusyNodeId == node.id,
                            onCheckXServer = { onCheckXServerNode(node) },
                            onRuntimeStart = { onSetXServerRuntime(node, true) },
                            onRuntimeStop = { onSetXServerRuntime(node, false) },
                            onConnectBrain = { onConnectPhoneWorker(node) },
                            hasXServerToken = hasXServerToken,
                            onSelect = { onSelectNode(node.id) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onRefresh,
                enabled = !isRefreshing,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(if (isRefreshing) "Probing..." else "Refresh")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@Composable
private fun NodeRow(
    node: ClusterNode,
    reachability: NodePhoneReachability?,
    isActiveTarget: Boolean,
    canSwitchNode: Boolean,
    xServerInfo: String?,
    xServerBusy: Boolean,
    onCheckXServer: () -> Unit,
    onRuntimeStart: () -> Unit,
    onRuntimeStop: () -> Unit,
    onConnectBrain: () -> Unit,
    hasXServerToken: Boolean,
    onSelect: () -> Unit,
) {
    val (dotColor, statusLabel) = when {
        node.isOnline -> Color(0xFF10B981) to "Online"
        node.isStandby -> Color(0xFFF59E0B) to "Standby"
        else -> Color(0xFF94A3B8) to "Offline"
    }

    val endpointParts = buildList {
        if (node.specs.isNotBlank()) add(node.specs)
        val addr = node.primaryAddress
        if (addr.isNotBlank()) add(addr)
        if (node.latencyMs > 0 && node.isOnline) add("Hub ${node.latencyMs}ms")
    }
    val seenText = formatRelativeLastSeen(node.lastSeen)

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isActiveTarget) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f)
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = node.name,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = dotColor.copy(alpha = 0.15f),
                ) {
                    Text(
                        text = "Hub: $statusLabel",
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            if (node.role.isNotBlank()) {
                Text(
                    text = node.role,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (endpointParts.isNotEmpty()) {
                Text(
                    text = endpointParts.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val phoneLabel = when {
                        reachability == null -> "Seen $seenText"
                        reachability.reachable -> "Phone→${reachability.routeLabel} ${reachability.latencyMs}ms"
                        else -> "Seen $seenText · Phone unreachable"
                    }
                    val phoneColor = if (reachability?.reachable == true) {
                        Color(0xFF10B981)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = phoneLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = phoneColor,
                    )

                    if (node.ollamaReady) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Color(0xFF6366F1).copy(alpha = 0.15f),
                        ) {
                            Text(
                                text = if (node.models.isNotEmpty()) "Ollama (${node.models.size})" else "Ollama",
                                color = Color(0xFF6366F1),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }

                if (isActiveTarget) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                    ) {
                        Text(
                            text = "Active",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                } else if (canSwitchNode && (node.isOnline || reachability?.reachable == true)) {
                    Text(
                        text = "Use Target",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(onClick = onSelect)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            val isPhoneWorker = node.xserverPort > 0 ||
                node.id.contains("xserver", ignoreCase = true) ||
                node.id.contains("realme", ignoreCase = true) ||
                node.id.contains("phone", ignoreCase = true)
            if (isPhoneWorker) {
                androidx.compose.material3.HorizontalDivider()
                Text(
                    "Direct worker · port ${node.xserverPort.takeIf { it > 0 } ?: 19091}",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    when {
                        xServerBusy -> "Contacting ${node.name}…"
                        xServerInfo != null -> "Last result: $xServerInfo"
                        else -> "Not checked. Save a pairing, then check the connection."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (xServerBusy) {
                    androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    androidx.compose.material3.Button(onClick = onConnectBrain, enabled = hasXServerToken) {
                        Text("Connect Brain")
                    }
                    Text(
                        if (hasXServerToken) {
                            "Sends this app's Hub key to ${node.name} so it joins X-Brain automatically."
                        } else {
                            "Save the worker pairing above first — Connect Brain needs it."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    androidx.compose.material3.OutlinedButton(onClick = onCheckXServer) {
                        Text("Check ${node.name} connection")
                    }
                    TextButton(onClick = onRuntimeStart) { Text("Start runtime on ${node.name}") }
                    TextButton(onClick = onRuntimeStop) {
                        Text("Stop runtime on ${node.name}", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

private fun formatRelativeLastSeen(lastSeenEpochSec: Long): String {
    if (lastSeenEpochSec <= 0L) return "never"
    val diffSec = (System.currentTimeMillis() / 1000L - lastSeenEpochSec).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86400L}d ago"
    }
}

@Composable
private fun ContextPill(
    icon: ImageVector,
    label: String,
    tag: String,
    accentColor: Color,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(accentColor.copy(alpha = 0.15f))
                .padding(horizontal = 4.dp, vertical = 1.dp),
        ) {
            Text(
                text = tag,
                color = accentColor,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = accentColor,
            modifier = Modifier.size(13.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
