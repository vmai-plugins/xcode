package digital.vmstudio.code.feature.ai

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
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import digital.vmstudio.code.core.project.ClusterNode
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
    onOpenProjectPicker: () -> Unit,
    onOpenServerPicker: () -> Unit,
    onOpenConnectors: () -> Unit = {},
    onRefreshCluster: () -> Unit = {},
    activeServer: ChatServerOption? = null,
    onVerifyFolder: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    var showClusterDialog by remember { mutableStateOf(false) }

    if (showClusterDialog) {
        ClusterInfoDialog(
            nodes = clusterNodes,
            onDismiss = { showClusterDialog = false },
            onRefresh = onRefreshCluster,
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

            if (onVerifyFolder != null) {
                ContextPill(
                    icon = Icons.Default.FolderOpen,
                    label = "Verify folder",
                    tag = "SFTP",
                    accentColor = MaterialTheme.colorScheme.primary,
                    onClick = onVerifyFolder,
                )
            }

            // Optional Pill 3: Live Compute Nodes (shown only when real telemetry nodes are online)
            val onlineNode = clusterNodes.firstOrNull { it.isOnline }
            if (onlineNode != null) {
                ContextPill(
                    icon = Icons.Default.AutoAwesome,
                    label = "${onlineNode.name.substringBefore(" (")} · ${onlineNode.latencyMs}ms",
                    tag = "NODE",
                    accentColor = Color(0xFF10B981),
                    onClick = { showClusterDialog = true },
                )
            }
        }
    }
}

@Composable
private fun ClusterInfoDialog(
    nodes: List<ClusterNode>,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = Color(0xFF10B981),
                )
                Text("Connected Compute Nodes")
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (nodes.isEmpty()) {
                    Text(
                        "No live telemetry nodes detected. Local Phone storage and your configured SSH servers remain ready.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    nodes.forEach { node ->
                        NodeRow(
                            name = node.name,
                            specs = "${node.specs} · ${node.ip}${if (node.latencyMs > 0) " (${node.latencyMs}ms)" else ""}",
                            status = node.status,
                            statusLabel = if (node.isOnline) "Online" else "Offline",
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onRefresh()
                onDismiss()
            }) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(imageVector = Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("Refresh")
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
    name: String,
    specs: String,
    status: String,
    statusLabel: String,
) {
    val isOnline = status.equals("online", ignoreCase = true)
    val dotColor = if (isOnline) Color(0xFF10B981) else Color(0xFF94A3B8)

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = specs,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = dotColor.copy(alpha = 0.15f),
            ) {
                Text(
                    text = statusLabel,
                    color = dotColor,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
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
