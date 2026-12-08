package digital.vmstudio.code.core.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import digital.vmstudio.code.core.ui.theme.VmTheme

/**
 * Displays an SSH host-key algorithm label and SHA-256 fingerprint inside a consistent surface block.
 */
@Composable
fun HostKeyFingerprintSection(
    label: String,
    keyType: String,
    fingerprint: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(VmTheme.spacing.sm),
    ) {
        Text(
            text = if (label.isNotBlank()) "$label ($keyType)" else keyType,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = fingerprint,
            style = VmTheme.code.mono,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
