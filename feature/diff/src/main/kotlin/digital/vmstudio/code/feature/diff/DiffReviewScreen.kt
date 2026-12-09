package digital.vmstudio.code.feature.diff

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * A single line rendered by the diff viewer.
 */
enum class DiffLineType { CONTEXT, ADDED, REMOVED }

data class DiffLine(
    val type: DiffLineType,
    val text: String,
)

/**
 * A file's changes produced by an agent edit.
 */
data class FileDiff(
    val path: String,
    val lines: List<DiffLine>,
) {
    val additions: Int = lines.count { it.type == DiffLineType.ADDED }
    val removals: Int = lines.count { it.type == DiffLineType.REMOVED }
}

/**
 * Screen where the user reviews, accepts or rejects changes made by the agent.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiffReviewScreen(
    diff: FileDiff,
    onAccept: () -> Unit,
    onReject: () -> Unit,
) {
    var status by remember {
        mutableStateOf<DiffStatus>(DiffStatus.Pending)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Diff Review") },
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = diff.path,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            StatBadge(label = "+${diff.additions}", color = MaterialTheme.colorScheme.primary)
            StatBadge(label = "-${diff.removals}", color = MaterialTheme.colorScheme.error)
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
        ) {
            items(diff.lines) { line ->
                DiffLineRow(line)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    status = DiffStatus.Accepted
                    onAccept()
                },
                enabled = status == DiffStatus.Pending,
                modifier = Modifier.weight(1f),
            ) {
                Text("Accept")
            }
            OutlinedButton(
                onClick = {
                    status = DiffStatus.Rejected
                    onReject()
                },
                enabled = status == DiffStatus.Pending,
                modifier = Modifier.weight(1f),
            ) {
                Text("Reject")
            }
        }
    }
}

enum class DiffStatus { Pending, Accepted, Rejected }

@Composable
private fun StatBadge(label: String, color: androidx.compose.ui.graphics.Color) {
    Card(
        colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.1f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun DiffLineRow(line: DiffLine) {
    val color = when (line.type) {
        DiffLineType.ADDED -> MaterialTheme.colorScheme.primary
        DiffLineType.REMOVED -> MaterialTheme.colorScheme.error
        DiffLineType.CONTEXT -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val prefix = when (line.type) {
        DiffLineType.ADDED -> "+"
        DiffLineType.REMOVED -> "-"
        DiffLineType.CONTEXT -> " "
    }

    Row(modifier = Modifier.fillMaxWidth()) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = prefix,
            color = color,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = line.text,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}