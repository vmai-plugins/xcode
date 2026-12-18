package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.ai.provider.GatewayStatus
import digital.vmstudio.code.core.ai.provider.GatewayStatusMonitor
import digital.vmstudio.code.core.ui.theme.VmTheme

/**
 * Displays a clean, human-readable gateway status card in the AI chat UI.
 *
 * Never shows raw source code, Kotlin internals, or HTTP response bodies.
 * Shows: online/offline/auth/error, model count, latency, endpoint, and
 * when it was last checked.
 */
@Composable
fun GatewayStatusCard(
    monitor: GatewayStatusMonitor,
    status: GatewayStatus,
    onRefresh: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val isRefreshing = remember { mutableStateOf(false) }

    val icon = when (status) {
        is GatewayStatus.Online -> Icons.Default.CloudDone
        is GatewayStatus.Offline -> Icons.Default.CloudOff
        is GatewayStatus.NotAuthenticated -> Icons.Default.VisibilityOff
        is GatewayStatus.Error -> Icons.Default.Error
        is GatewayStatus.Unknown -> Icons.Default.Info
    }

    val iconColor = when (status) {
        is GatewayStatus.Online -> VmTheme.colors.success
        is GatewayStatus.Offline -> VmTheme.colors.warning
        is GatewayStatus.NotAuthenticated -> VmTheme.colors.warning
        is GatewayStatus.Error -> VmTheme.colors.error
        is GatewayStatus.Unknown -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val surfaceColor = when (status) {
        is GatewayStatus.Online -> VmTheme.colors.success.copy(alpha = 0.10f)
        is GatewayStatus.Offline -> VmTheme.colors.warning.copy(alpha = 0.10f)
        is GatewayStatus.NotAuthenticated -> VmTheme.colors.warning.copy(alpha = 0.10f)
        is GatewayStatus.Error -> VmTheme.colors.error.copy(alpha = 0.10f)
        is GatewayStatus.Unknown -> MaterialTheme.colorScheme.surfaceContainerHigh
    }

    val borderColor = when (status) {
        is GatewayStatus.Online -> VmTheme.colors.success.copy(alpha = 0.40f)
        is GatewayStatus.Offline -> VmTheme.colors.warning.copy(alpha = 0.40f)
        is GatewayStatus.NotAuthenticated -> VmTheme.colors.warning.copy(alpha = 0.40f)
        is GatewayStatus.Error -> VmTheme.colors.error.copy(alpha = 0.40f)
        is GatewayStatus.Unknown -> MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = surfaceColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header row: icon + status text + refresh
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = androidx.compose.foundation.horizontalArrangement.Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.horizontalArrangement.Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = status.summary,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                        if (status.checkedAtMillis > 0) {
                            Text(
                                text = "Last checked ${status.checkedAtAgo()}",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (status !is GatewayStatus.Online || isRefreshing.value) {
                    if (isRefreshing.value) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        IconButton(
                            onClick = {
                                isRefreshing.value = true
                                onRefresh()
                                isRefreshing.value = false
                            },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Refresh gateway status",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // Details
            when (status) {
                is GatewayStatus.Online -> {
                    status.endpoint?.let { endpoint ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = androidx.compose.foundation.horizontalArrangement.Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lan,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = endpoint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                    status.latencyMillis?.let { latency ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = androidx.compose.foundation.horizontalArrangement.Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Speed,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "Latency: $latency ms · ${status.modelCount} models (${status.freeModelCount} free)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } ?: run {
                        Text(
                            text = "${status.modelCount} models available (${status.freeModelCount} free)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                is GatewayStatus.Offline -> {
                    status.reason?.let { reason ->
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    status.suggestedAction?.let { action ->
                        Text(
                            text = action,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                        )
                    }
                }
                is GatewayStatus.NotAuthenticated -> {
                    status.reason?.let { reason ->
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                        )
                    }
                    status.suggestedAction?.let { action ->
                        Text(
                            text = action,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                        )
                    }
                    status.endpoint?.let { endpoint ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = androidx.compose.foundation.horizontalArrangement.Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lan,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "Endpoint: $endpoint",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                is GatewayStatus.Error -> {
                    status.reason?.let { reason ->
                        Text(
                            text = reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                        )
                    }
                    status.suggestedAction?.let { action ->
                        Text(
                            text = action,
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                        )
                    }
                }
                is GatewayStatus.Unknown -> {
                    Text(
                        text = "Open AI Settings to test your gateway connection.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
