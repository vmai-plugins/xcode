package digital.vmstudio.code.feature.connectors

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.connectors.drive.DriveCollection

@Composable
internal fun WorkspaceShortcuts(connected: Boolean, enabled: Boolean, onBrowse: (String) -> Unit) {
    Text("Quick access", style = MaterialTheme.typography.titleMedium)
    listOf(DriveCollection.RECENT, DriveCollection.STARRED, DriveCollection.SHEETS, DriveCollection.DOCS)
        .chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { collection ->
                    val (icon, color) = when (collection) {
                        DriveCollection.SHEETS -> Icons.Default.TableChart to Color(0xFF18885D)
                        DriveCollection.DOCS -> Icons.Default.Description to Color(0xFF356AD9)
                        DriveCollection.STARRED -> Icons.Default.Star to Color(0xFFAA6900)
                        else -> Icons.Default.History to Color(0xFF7852C6)
                    }
                    Surface(
                        onClick = { onBrowse(collection.name) }, enabled = enabled,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Surface(shape = RoundedCornerShape(12.dp), color = color, contentColor = Color.White) {
                                Icon(icon, null, Modifier.padding(9.dp).size(22.dp))
                            }
                            Text(collection.title, style = MaterialTheme.typography.titleSmall)
                        }
                    }
                }
            }
        }
    Text(
        if (connected) "Open a document for a text preview or a spreadsheet to export its first sheet as CSV."
        else "Choose a shortcut to sign in and open that view. Your personal Drive stays separate from X-Brain Drive.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
