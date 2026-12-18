package digital.vmstudio.code.feature.ai

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.ai.provider.GatewayStatusMonitor

@Composable
internal fun GatewayStatusCard(state: AgentChatUiState, onRefresh: () -> Unit, modifier: Modifier = Modifier) {
    val health = state.health
    // Show the status only when health is available and authenticated
    // OR when the gateway is checking.
    if (!state.isCheckingHealth && health != null && health.isAvailable && health.isAuthenticated) return

    Surface(
        onClick = onRefresh,
        enabled = !state.isCheckingHealth,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Text(
            text = GatewayStatusMonitor.summary(health, state.isCheckingHealth),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}
