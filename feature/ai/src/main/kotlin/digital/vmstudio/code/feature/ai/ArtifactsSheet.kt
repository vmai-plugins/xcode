package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class SessionArtifact(
    val filePath: String,
    val isReverted: Boolean = false,
)

/** Shows recorded command results and file edits alongside the latest request. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ArtifactsSheet(
    artifacts: List<SessionArtifact>,
    task: String?,
    commands: List<TranscriptItem.ToolCall>,
    isRunning: Boolean,
    projectName: String?,
    checklist: List<String>,
    onSaveChecklist: ((List<String>) -> Unit)?,
    onRerunCheck: ((String) -> Unit)?,
    onDraftFix: (String) -> Unit,
    onOpenDiff: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var checklistDraft by rememberSaveable(projectName) { mutableStateOf<String?>(null) }
    checklistDraft?.let { draft ->
        val entries = draft.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().toList()
        val valid = entries.size <= 20 && entries.all { it.length <= 512 }
        AlertDialog(
            onDismissRequest = { checklistDraft = null },
            title = { Text("Edit verification checklist") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 12_000) checklistDraft = it },
                    label = { Text("One command per line") },
                    supportingText = { Text("Up to 20 commands, 512 characters each.") },
                    isError = !valid,
                    minLines = 3,
                    maxLines = 8,
                )
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    onSaveChecklist?.invoke(entries)
                    checklistDraft = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { checklistDraft = null }) { Text("Cancel") } },
        )
    }
    val (checks, otherCommands) = remember(commands) {
        commands.map { command -> command to command.command?.let(::checkKind) }
            .partition { (_, kind) -> kind != null }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        modifier = modifier,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Task Review", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Close") }
            }
            HorizontalDivider()
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            ) {
                if (task != null) {
                    item {
                        Text("Latest request", style = MaterialTheme.typography.titleSmall)
                        Text(task, maxLines = 5, overflow = TextOverflow.Ellipsis)
                    }
                }
                item {
                    if (projectName != null) {
                        Text("$projectName checklist", style = MaterialTheme.typography.titleSmall)
                        if (onSaveChecklist != null) {
                            TextButton(enabled = !isRunning, onClick = { checklistDraft = checklist.joinToString("\n") }) {
                                Text(if (checklist.isEmpty()) "Add expected checks" else "Edit checklist")
                            }
                        }
                        if (checklist.isNotEmpty() && onRerunCheck == null) {
                            Text("Run checks from a conversation in the project's SSH workspace.")
                        }
                    }
                }
                items(checklist, key = { "expected-$it" }) { expected ->
                    val evidence = latestCheckEvidence(expected, commands)
                    val outcome = evidence?.let { commandOutcome(it, isRunning).label } ?: "Missing · no matching command"
                    Text(digital.vmstudio.code.core.common.log.SecretRedactor.redact(expected), fontFamily = FontFamily.Monospace)
                    Text(outcome, style = MaterialTheme.typography.labelMedium)
                    if (onRerunCheck != null) {
                        TextButton(enabled = !isRunning, onClick = { onRerunCheck(expected) }) {
                            Text(if (evidence == null) "Run check" else "Rerun check")
                        }
                    }
                }
                item {
                    Text("Verification · latest turn", style = MaterialTheme.typography.titleSmall)
                    if (checks.isEmpty()) Text("No verification checks recorded.")
                }
                items(checks, key = { "check-" + it.first.id }) { (command, kind) ->
                    ReviewCommandRow(command, isRunning, onDraftFix, kind)
                }
                if (otherCommands.isNotEmpty()) {
                    item { Text("Other commands", style = MaterialTheme.typography.titleSmall) }
                    items(otherCommands, key = { "command-" + it.first.id }) { (command, _) ->
                        ReviewCommandRow(command, isRunning, onDraftFix, kind = null)
                    }
                }
                item {
                    Text("Files edited in this chat", style = MaterialTheme.typography.titleSmall)
                    if (artifacts.isEmpty()) Text("No file edits recorded.")
                }
                items(artifacts, key = { "file-" + it.filePath }) { artifact ->
                    ArtifactCard(
                        artifact = artifact,
                        onOpenDiff = { onDismiss(); onOpenDiff(artifact.filePath) },
                        onOpenFile = { onDismiss(); onOpenFile(artifact.filePath) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ReviewCommandRow(
    tool: TranscriptItem.ToolCall,
    isRunning: Boolean,
    onDraftFix: (String) -> Unit,
    kind: CheckKind?,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val command = digital.vmstudio.code.core.common.log.SecretRedactor.redact(tool.command)
    val outcome = commandOutcome(tool, isRunning)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(listOfNotNull(kind?.label, outcome.label).joinToString(" · "), style = MaterialTheme.typography.labelMedium)
            Text(command, fontFamily = FontFamily.Monospace, maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "Hide details" else "Show command & output")
            }
            if (expanded) {
                val output = digital.vmstudio.code.core.common.log.SecretRedactor.redact(tool.output)
                Text(output.take(12_000).ifBlank { "No output recorded." }, fontFamily = FontFamily.Monospace)
                if (output.length > 12_000) Text("Output shortened.")
                if (!isRunning && outcome == CommandOutcome.FAILED) {
                    TextButton(onClick = { onDraftFix(command) }) { Text("Draft a fix request") }
                }
            }
        }
    }
}

@Composable
private fun ArtifactCard(
    artifact: SessionArtifact,
    onOpenDiff: () -> Unit,
    onOpenFile: () -> Unit,
) {
    val fileName = artifact.filePath.substringAfterLast('/')
    val directory = artifact.filePath.substringBeforeLast('/', "")

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Code,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = fileName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (artifact.isReverted) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
                            ) {
                                Text(
                                    text = "Reverted",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    if (directory.isNotBlank()) {
                        Text(
                            text = directory,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenDiff),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Difference,
                            contentDescription = "Diff",
                            tint = Color(0xFF4CAF50),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Diff",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenFile),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.FolderOpen,
                            contentDescription = "Open in editor",
                            tint = Color(0xFF60A5FA),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Open",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}
