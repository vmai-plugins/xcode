package digital.vmstudio.code.feature.ai

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.PlayArrow
import digital.vmstudio.code.core.common.error.displayText
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Difference
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import digital.vmstudio.code.core.ui.theme.VmColorPalette
import digital.vmstudio.code.core.ui.theme.contrastOnColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.widget.Toast
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import digital.vmstudio.code.core.voice.VoiceManager
import digital.vmstudio.code.core.voice.VoiceManagerEntryPoint
import dagger.hilt.android.EntryPointAccessors
import digital.vmstudio.code.core.ui.component.VmErrorPanel
import digital.vmstudio.code.core.ui.markdown.MarkdownText
import digital.vmstudio.code.core.ui.theme.VmTheme
import kotlinx.coroutines.delay

internal sealed interface TranscriptRowItem {
    val id: String
    data class Single(val item: TranscriptItem) : TranscriptRowItem {
        override val id: String get() = item.id
    }
    data class ToolBatch(
        override val id: String,
        val tools: List<TranscriptItem.ToolCall>,
    ) : TranscriptRowItem
}

internal fun groupTranscript(items: List<TranscriptItem>): List<TranscriptRowItem> {
    if (items.isEmpty()) return emptyList()
    val result = mutableListOf<TranscriptRowItem>()
    val toolBuffer = mutableListOf<TranscriptItem.ToolCall>()

    fun flushToolBuffer() {
        if (toolBuffer.isEmpty()) return
        if (toolBuffer.size == 1) {
            result += TranscriptRowItem.Single(toolBuffer.first())
        } else {
            result += TranscriptRowItem.ToolBatch(
                id = "batch-${toolBuffer.first().id}",
                tools = toolBuffer.toList(),
            )
        }
        toolBuffer.clear()
    }

    for (item in items) {
        if (item is TranscriptItem.ToolCall) {
            toolBuffer += item
        } else {
            flushToolBuffer()
            result += TranscriptRowItem.Single(item)
        }
    }
    flushToolBuffer()
    return result
}

/**
 * Living Agentic Loop Accordion:
 * Displays autonomous multi-step tool iterations with real-time status,
 * telemetry breakdowns, step counters, and collapsible syntax-highlighted traces.
 */
@Composable
internal fun ToolBatchRow(
    batch: TranscriptRowItem.ToolBatch,
    onOpenDiff: (String) -> Unit,
    onRollback: ((toolCallId: String, filePath: String) -> Unit)? = null,
    onPreview: ((String) -> Unit)? = null,
    onFixError: ((errorMessage: String) -> Unit)? = null,
    onInstallApk: ((apkPath: String) -> Unit)? = null,
    onApprove: (String) -> Unit = {},
    onReject: (String) -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    val isRunning = batch.tools.any { it.isRunning }
    val failed = batch.tools.count { it.isError }
    val readCount = batch.tools.count { it.name.contains("read", ignoreCase = true) || it.name.contains("list", ignoreCase = true) }
    val editCount = batch.tools.count { it.name.contains("edit", ignoreCase = true) || it.name.contains("write", ignoreCase = true) }
    val cmdCount = batch.tools.count { it.name.contains("command", ignoreCase = true) || it.name.contains("bash", ignoreCase = true) }
    val activeTool = batch.tools.lastOrNull { it.isRunning } ?: batch.tools.lastOrNull()

    val haptic = LocalHapticFeedback.current

    val borderColor = when {
        isRunning -> Color(0xFFA855F7).copy(alpha = 0.5f)
        failed == batch.tools.size -> MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
        failed > 0 -> Color(0xFFF59E0B).copy(alpha = 0.4f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header: Loop Status & Expand Action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        expanded = !expanded
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    if (isRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFFA855F7),
                        )
                        Text(
                            text = "Agent Running Steps",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                            color = Color(0xFFA855F7),
                        )
                    } else if (failed == batch.tools.size) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = "Failed",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Steps Interrupted",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else if (failed > 0) {
                        Icon(
                            imageVector = Icons.Default.WarningAmber,
                            contentDescription = "Recovered",
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Steps Retried & Resolved",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                            color = Color(0xFFF59E0B),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Complete",
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Agent Steps Executed",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    // Steps Counter Pill
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = "${batch.tools.size} steps",
                            style = VmTheme.code.mono.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = if (expanded) "Collapse" else "View trace",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Hide" else "Show",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // Summary Breakdown Chips (Visible always to give high-density insight)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (readCount > 0) {
                    StepSummaryChip(label = "$readCount read${if (readCount > 1) "s" else ""}", color = Color(0xFF38BDF8))
                }
                if (editCount > 0) {
                    StepSummaryChip(label = "$editCount edit${if (editCount > 1) "s" else ""}", color = Color(0xFF10B981))
                }
                if (cmdCount > 0) {
                    StepSummaryChip(label = "$cmdCount cmd${if (cmdCount > 1) "s" else ""}", color = Color(0xFFA855F7))
                }

                // If collapsed and running, show active step name
                if (!expanded && activeTool != null) {
                    Text(
                        text = "• ${activeTool.summary.ifBlank { activeTool.name }}",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Expanded Execution Trace
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    batch.tools.forEachIndexed { index, tool ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "#${index + 1}",
                                style = VmTheme.code.mono.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.padding(top = 4.dp),
                            )
                            Box(modifier = Modifier.weight(1f)) {
                                ToolRow(
                                    item = tool,
                                    onOpenDiff = onOpenDiff,
                                    onRollback = onRollback,
                                    onPreview = onPreview,
                                    onFixError = onFixError,
                                    onInstallApk = onInstallApk,
                                    onApprove = onApprove,
                                    onReject = onReject,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepSummaryChip(label: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.12f),
    ) {
        Text(
            text = label,
            style = VmTheme.code.mono.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

/**
 * Message Row in the conversation transcript.
 */
@Composable
internal fun TranscriptRow(
    item: TranscriptItem,
    onOpenDiff: (String) -> Unit,
    onRollback: ((toolCallId: String, filePath: String) -> Unit)? = null,
    onPreview: ((String) -> Unit)? = null,
    onEditPrompt: ((text: String, promptId: String) -> Unit)? = null,
    onDeletePrompt: ((promptId: String, text: String) -> Unit)? = null,
    onFixError: ((errorMessage: String) -> Unit)? = null,
    onInstallApk: ((apkPath: String) -> Unit)? = null,
    onApprove: (String) -> Unit = {},
    onReject: (String) -> Unit = {},
    chatBubbleColorHex: String? = null,
) {
    val spacing = VmTheme.spacing

    when (item) {
        is TranscriptItem.UserPrompt -> Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            horizontalAlignment = Alignment.End,
        ) {
            val defaultBubbleColor = MaterialTheme.colorScheme.primaryContainer
            val defaultTextColor = MaterialTheme.colorScheme.onPrimaryContainer
            val parsedColor = remember(chatBubbleColorHex) {
                VmColorPalette.tryParseHexOrNull(chatBubbleColorHex)
            }
            val bubbleColor = parsedColor ?: defaultBubbleColor
            val bubbleTextColor = if (parsedColor != null) {
                parsedColor.contrastOnColor()
            } else {
                defaultTextColor
            }
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = bubbleColor,
                border = BorderStroke(1.dp, bubbleColor.copy(alpha = 0.6f)),
                modifier = Modifier.widthIn(max = 340.dp),
            ) {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp),
                    color = bubbleTextColor,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }

            val context = LocalContext.current
            @Suppress("DEPRECATION")
            val clipboardManager = LocalClipboardManager.current
            val haptic = LocalHapticFeedback.current

            Row(
                modifier = Modifier.padding(top = 2.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Copy Prompt to clipboard
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        clipboardManager.setText(AnnotatedString(item.text))
                        Toast.makeText(context, "Copied prompt", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy prompt",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(15.dp),
                    )
                }

                // Edit Prompt (populate ChatComposer & focus keyboard)
                if (onEditPrompt != null) {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onEditPrompt(item.text, item.id)
                        },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Edit prompt in composer",
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                // Delete & Edit Prompt (rewinds turn and loads text into composer so user can edit)
                if (onDeletePrompt != null) {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onDeletePrompt(item.id, item.text)
                        },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "Delete & Edit prompt",
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }

        // The reply is plain text on the page, not a bubble.
        is TranscriptItem.AssistantText -> SourceReply(item.id, item.text) { AssistantReply(item.text) }

        // Formatted while it streams, not only once finished: raw `**`, `##` and
        // table pipes showed for the whole length of a long reply.
        is TranscriptItem.StreamingText -> if (isLongSourceReply(item.text)) {
            SourceReply(item.id, item.text) { MarkdownText(markdown = item.text + "▌") }
        } else MarkdownText(
            markdown = item.text + "▌",
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            selectable = false,
        )

        is TranscriptItem.Reasoning -> CollapsibleReasoning(item)

        is TranscriptItem.SubagentRun -> SubagentRow(item)

        is TranscriptItem.ToolCall ->
            ToolRow(
                item = item,
                onOpenDiff = onOpenDiff,
                onRollback = onRollback,
                onPreview = onPreview,
                onFixError = onFixError,
                onInstallApk = onInstallApk,
                onApprove = onApprove,
                onReject = onReject,
            )

        is TranscriptItem.Diagnostic -> Surface(
            shape = RoundedCornerShape(8.dp),
            color = VmTheme.colors.codeSurface,
            border = BorderStroke(1.dp, VmTheme.colors.divider),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = item.text,
                style = VmTheme.code.mono.copy(fontSize = 11.sp),
                color = if (item.isStderr) {
                    VmTheme.colors.warning
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(spacing.sm),
            )
        }

        is TranscriptItem.RunSummary -> {
            // Clean, non-cluttered footer: Gemini / Claude style (no token noise or heavy boxes)
            if (item.isError) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                    modifier = Modifier.padding(vertical = 2.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "Turn failed after ${item.durationMillis / 1000}s",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            } else if (item.costUsd > 0.0) {
                Text(
                    text = "$%.4f".format(item.costUsd),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                )
            }
        }

        is TranscriptItem.Failure -> Column(modifier = Modifier.fillMaxWidth()) {
            VmErrorPanel(error = item.error)
            if (onFixError != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFA855F7).copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, Color(0xFFA855F7).copy(alpha = 0.4f)),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onFixError(item.error.displayText()) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Build,
                            contentDescription = "Auto-Fix with AI",
                            tint = Color(0xFFA855F7),
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "Auto-Fix with AI",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                            color = Color(0xFFA855F7),
                        )
                    }
                }
            }
        }
    }
}

/** Antigravity-style compact reasoning line. */
@Composable
private fun CollapsibleReasoning(item: TranscriptItem.Reasoning) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 3.dp, horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Thought",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = if (expanded) "Hide" else "Show",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp),
            ) {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
    }
}

/**
 * Antigravity-style Subagent Swarm Execution Card.
 */
@Composable
private fun SubagentRow(item: TranscriptItem.SubagentRun) {
    var expanded by remember { mutableStateOf(false) }

    val roleColor = when (item.role.lowercase()) {
        "research", "explorer" -> Color(0xFF38BDF8)
        "architect" -> Color(0xFFA78BFA)
        "auditor", "security" -> Color(0xFFF87171)
        "tester", "qa" -> Color(0xFF34D399)
        "coder", "developer" -> Color(0xFFFBBF24)
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, roleColor.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    if (item.isRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = roleColor,
                        )
                    } else if (item.isError) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = "Failed",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Complete",
                            tint = VmTheme.colors.success,
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = roleColor.copy(alpha = 0.15f),
                    ) {
                        Text(
                            text = item.role.uppercase(),
                            style = VmTheme.code.mono.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            color = roleColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }

                    Text(
                        text = item.prompt,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (expanded) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HorizontalDivider(color = VmTheme.colors.divider)
                    if (!item.summary.isNullOrBlank()) {
                        Text(
                            text = "Report & Findings:",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = VmTheme.colors.codeSurface,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = item.summary,
                                style = VmTheme.code.mono.copy(fontSize = 11.sp, lineHeight = 16.sp),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    } else if (item.isRunning) {
                        Text(
                            text = "Executing subagent loop in background...",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, fontStyle = FontStyle.Italic),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Antigravity-style tight tool execution row (e.g. "Analyzed ◧ file.kt #L1-60", "Edited ◧ file.kt +1 -0").
 */
@Composable
private fun ToolRow(
    item: TranscriptItem.ToolCall,
    onOpenDiff: (String) -> Unit,
    onRollback: ((toolCallId: String, filePath: String) -> Unit)? = null,
    onPreview: ((String) -> Unit)? = null,
    onFixError: ((errorMessage: String) -> Unit)? = null,
    onInstallApk: ((apkPath: String) -> Unit)? = null,
    onApprove: (String) -> Unit = {},
    onReject: (String) -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    val hasOutput = !item.output.isNullOrBlank()
    val isEdit = isFileChange(item.name)
    val isRead = item.name.contains("read", ignoreCase = true) || item.name.contains("view", ignoreCase = true)
    val isSearch = item.name.contains("search", ignoreCase = true) || item.name.contains("grep", ignoreCase = true)
    val isCmd = item.name.contains("command", ignoreCase = true) || item.name.contains("bash", ignoreCase = true)

    val verb = when {
        isEdit -> "Edited"
        isRead -> "Analyzed"
        isSearch -> "Search"
        isCmd -> "Ran"
        else -> item.name.replace("_", " ").replaceFirstChar { it.uppercase() }
    }

    val targetName = when {
        item.affectedPath != null -> item.affectedPath.substringAfterLast('/')
        item.summary.isNotBlank() -> {
            val s = item.summary
            s.removePrefix("Read ")
                .removePrefix("View ")
                .removePrefix("Write ")
                .removePrefix("Edit ")
                .removePrefix("Analyzed ")
                .removePrefix("Search ")
                .removePrefix("Ran ")
        }
        else -> item.name
    }

    val rawOutput = item.output.orEmpty()
    val diffPlus = if (isEdit && hasOutput) {
        rawOutput.lines().count { it.startsWith("+") && !it.startsWith("+++") }.takeIf { it > 0 }
    } else null
    val diffMinus = if (isEdit && hasOutput) {
        rawOutput.lines().count { it.startsWith("-") && !it.startsWith("---") }.takeIf { it > 0 }
    } else null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .clickable(enabled = hasOutput || item.isPendingApproval) { if (hasOutput) expanded = !expanded }
                .padding(vertical = 3.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = verb,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Antigravity Purple glyph badge
            if (item.isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = Color(0xFFA855F7),
                )
            } else if (item.isPendingApproval) {
                Icon(
                    imageVector = Icons.Default.WarningAmber,
                    contentDescription = "Pending Approval",
                    tint = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                    modifier = Modifier.size(13.dp),
                )
            } else if (item.isError) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(13.dp),
                )
            } else {
                Icon(
                    imageVector = when {
                        isEdit -> Icons.Default.Edit
                        isSearch -> Icons.Default.Search
                        isCmd -> Icons.Default.Terminal
                        else -> Icons.Default.Code
                    },
                    contentDescription = null,
                    tint = Color(0xFFA855F7),
                    modifier = Modifier.size(13.dp),
                )
            }

            Text(
                text = targetName,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )

            if (item.isPendingApproval) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onReject(item.id) }, colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                        Text("Reject")
                    }
                    TextButton(onClick = { onApprove(item.id) }, colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary)) {
                        Text("Approve")
                    }
                }
            } else {
                if (diffPlus != null) {
                    Text(
                        text = "+$diffPlus",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        color = Color(0xFF22C55E),
                    )
                }
                if (diffMinus != null) {
                    Text(
                        text = "-$diffMinus",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                        color = Color(0xFFEF4444),
                    )
                }

                item.affectedPath?.let { path ->
                    FileActions(item, path, onOpenDiff, onRollback, onPreview)
                }

            val apkCandidate = remember(item.output, item.affectedPath) {
                if (item.affectedPath?.endsWith(".apk", ignoreCase = true) == true) {
                    item.affectedPath
                } else if (!item.output.isNullOrBlank() && item.output.contains(".apk", ignoreCase = true)) {
                    val match = Regex("""([a-zA-Z0-9_\-\./\\]+\.apk)""").find(item.output)
                    match?.value
                } else null
            }

            if (apkCandidate != null && onInstallApk != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFF10B981).copy(alpha = 0.18f),
                    border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.5f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onInstallApk(apkCandidate) }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = "Install APK",
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = "Install APK",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                            color = Color(0xFF10B981),
                        )
                    }
                }
            }

            if (item.isError && onFixError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFFA855F7).copy(alpha = 0.18f),
                    border = BorderStroke(1.dp, Color(0xFFA855F7).copy(alpha = 0.5f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onFixError(item.output ?: item.summary) }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Build,
                            contentDescription = "Fix with AI",
                            tint = Color(0xFFA855F7),
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = "Fix with AI",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                            color = Color(0xFFA855F7),
                        )
                    }
                }
            }

            if (hasOutput) {
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        AnimatedVisibility(visible = expanded && hasOutput) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp),
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (item.isError) "Error Stack / Execution Output" else "Tool Execution Log",
                            style = VmTheme.code.mono.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                            color = if (item.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        @Suppress("DEPRECATION")
                        val clipboard = LocalClipboardManager.current
                        var copied by remember { mutableStateOf(false) }
                        Text(
                            text = if (copied) "✓ Copied" else "📋 Copy Log",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable {
                                    clipboard.setText(AnnotatedString(rawOutput))
                                    copied = true
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    val outputLines = rawOutput.lines()
                    val isDiff = outputLines.any { it.startsWith("+") || it.startsWith("-") }
                if (isDiff) {
                    Column(modifier = Modifier.padding(6.dp)) {
                        outputLines.take(300).forEach { line ->
                            val dim = MaterialTheme.colorScheme.onSurfaceVariant
                            val colors = VmTheme.colors
                            val (bg, textColor) = when {
                                line.startsWith("+++") || line.startsWith("---") ->
                                    Color.Transparent to dim
                                line.startsWith("+") ->
                                    colors.diffAddedBackground to colors.diffAddedGutter
                                line.startsWith("-") ->
                                    colors.diffRemovedBackground to colors.diffRemovedGutter
                                line.startsWith("@@") -> Color.Transparent to dim
                                else -> Color.Transparent to MaterialTheme.colorScheme.onSurface
                            }
                            Text(
                                text = line,
                                style = VmTheme.code.mono.copy(fontSize = 11.sp),
                                color = textColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(bg)
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                            )
                        }
                    }
                } else {
                    Text(
                        text = rawOutput,
                        style = VmTheme.code.mono.copy(fontSize = 11.sp),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                }
            }
        }
    }
    }
}

/** Rollback, diff and (for web pages) preview buttons on a row that changed a file. */
@Composable
private fun FileActions(
    item: TranscriptItem.ToolCall,
    path: String,
    onOpenDiff: (String) -> Unit,
    onRollback: ((toolCallId: String, filePath: String) -> Unit)?,
    onPreview: ((String) -> Unit)?,
) {
    var confirmRollback by remember { mutableStateOf(false) }
    if (confirmRollback && onRollback != null) {
        AlertDialog(
            onDismissRequest = { confirmRollback = false },
            title = { Text("Undo changes to ${path.substringAfterLast('/')}?") },
            text = {
                Text(
                    "The file goes back to its last committed version in git. Every " +
                        "uncommitted change in it is discarded, including your own and " +
                        "earlier edits by the agent.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRollback = false
                    onRollback(item.id, path)
                }) { Text("Undo changes", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmRollback = false }) { Text("Cancel") } },
        )
    }
    // Only an edit can be undone or reviewed: a read or a folder listing has nothing to
    // revert, and "undoing" a listing of "." used to discard every change in the repo.
    val changesFile = isFileChange(item.name)
    if (changesFile && item.isReverted) {
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Text(
                text = "Reverted",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    } else if (changesFile && onRollback != null) {
        IconButton(
            onClick = { confirmRollback = true },
            modifier = Modifier.size(24.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.Undo,
                contentDescription = "Rollback changes",
                tint = MaterialTheme.colorScheme.error.copy(alpha = 0.85f),
                modifier = Modifier.size(15.dp),
            )
        }
    }
    if (changesFile) {
        IconButton(
            onClick = { onOpenDiff(path) },
            modifier = Modifier.size(24.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Difference,
                contentDescription = "Review changes",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
        }
    }
    if (onPreview != null && isWebPage(path)) {
        IconButton(onClick = { onPreview(path) }, modifier = Modifier.size(24.dp)) {
            Icon(
                imageVector = Icons.Default.Visibility,
                contentDescription = "Preview page",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/** Tools that write a file, for both backends (Claude Code's and the gateway agent's). */
internal fun isFileChange(toolName: String): Boolean =
    toolName.lowercase() in FILE_CHANGING_TOOLS

private val FILE_CHANGING_TOOLS = setOf(
    "edit", "multiedit", "write", "notebookedit", "write_file", "edit_file",
)

internal fun isWebPage(path: String): Boolean =
    path.endsWith(".html", ignoreCase = true) || path.endsWith(".htm", ignoreCase = true)

/** A reply as plain text on the page, with copy and voice TTS read-out buttons. */
@Composable
private fun AssistantReply(text: String) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current

    // Single shared VoiceManager instance (Hilt singleton) — no per-message TextToSpeech.
    val voiceManager = EntryPointAccessors.fromApplication(
        context.applicationContext,
        VoiceManagerEntryPoint::class.java,
    ).voiceManager()

    // Collect the speaking state so the icon reflects actual TTS activity.
    val isSpeaking by voiceManager.isSpeaking.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        MarkdownText(markdown = text)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    clipboard.setText(AnnotatedString(text))
                    Toast.makeText(context, "Copied reply", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = "Copy reply",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }

            IconButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (isSpeaking) {
                        voiceManager.stopSpeaking()
                    } else {
                        val speechText = stripMarkdownForSpeech(text)
                        voiceManager.speakNaturally(speechText)
                    }
                },
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = if (isSpeaking) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = if (isSpeaking) "Stop voice" else "Read out loud",
                    tint = if (isSpeaking) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * A live "Thinking… 12s" line while the agent works with nothing else moving.
 *
 * Without it a run looked dead: a reasoning model can think for a minute before
 * its first word, and the transcript showed only the user's message. Hidden while
 * reply text streams in or a tool row already shows its own spinner.
 */
internal fun LazyListScope.runStatus(isRunning: Boolean, transcript: List<TranscriptItem>) {
    if (!isRunning) return
    val label = when (val last = transcript.lastOrNull()) {
        is TranscriptItem.StreamingText -> return
        is TranscriptItem.ToolCall -> if (last.isRunning) return else "Reading the results"
        else -> "Thinking"
    }
    item(key = RUN_STATUS_KEY) { RunStatusRow(label) }
}

@Composable
private fun RunStatusRow(label: String) {
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(ONE_SECOND_MILLIS)
            seconds++
        }
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color(0xFFA855F7).copy(alpha = 0.08f),
        border = BorderStroke(1.dp, Color(0xFFA855F7).copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFFA855F7),
                )
                Text(
                    text = "$label…",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium, fontSize = 12.sp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Surface(
                shape = RoundedCornerShape(6.dp),
                color = Color(0xFFA855F7).copy(alpha = 0.15f),
            ) {
                Text(
                    text = "${seconds}s",
                    style = VmTheme.code.mono.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                    color = Color(0xFFA855F7),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

private const val RUN_STATUS_KEY = "run-status"
private const val ONE_SECOND_MILLIS = 1_000L

private val TTS_MARKUP_REGEX = Regex("[#*`_~>\\[\\]]")
private val TTS_URL_REGEX = Regex("\\(https?://[^)]+\\)")
private val TTS_CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```")
private val TTS_INLINE_CODE_REGEX = Regex("`[^`]+`")
private val TTS_HEADING_REGEX = Regex("^#{1,6}\\s+", RegexOption.MULTILINE)
private val TTS_BULLET_REGEX = Regex("^[\\-•*+]\\s+", RegexOption.MULTILINE)
private val TTS_DOUBLE_SPACE_REGEX = Regex("\\s{2,}")

/**
 * Converts assistant markdown reply text into speech-friendly plain text:
 * - Removes code blocks entirely (replaced with "code block")
 * - Expands inline code as "code [name]"
 * - Removes headings/bullets as list cues
 * - Strips URLs (says nothing rather than reading raw links)
 * - Collapses whitespace
 * - Limits length so long replies don't dominate the conversation
 */
private fun stripMarkdownForSpeech(text: String): String {
    val result = text
        // Code blocks → say "code block" once
        .replace(TTS_CODE_BLOCK_REGEX, " code block ")
        // Inline code → say "code <name>"
        .replace(TTS_INLINE_CODE_REGEX) { match ->
            val inner = match.value.trim('`').trim()
            if (inner.isBlank()) " code " else " code $inner "
        }
        // Headings → newline
        .replace(TTS_HEADING_REGEX, "")
        // Bullets → pause-friendly prefix
        .replace(TTS_BULLET_REGEX, " point ")
        // URLs → nothing
        .replace(TTS_URL_REGEX, "")
        // Remaining markdown punctuation
        .replace(TTS_MARKUP_REGEX, "")
        // Collapse whitespace
        .replace(TTS_DOUBLE_SPACE_REGEX, " ")
        .trim()

    return result.take(1500).let {
        if (result.length > 1500) it + "..." else it
    }
}

/**
 * Keeps the newest output in view while the user is reading at the bottom, also
 * as a long reply grows inside one row, and leaves them alone once they scroll up
 * to read something earlier.
 */
@Composable
internal fun FollowTail(
    listState: LazyListState,
    transcript: List<TranscriptItem>,
    initialFollowing: Boolean = true,
    onFollowingChanged: (Boolean) -> Unit = {},
) {
    var following by remember { mutableStateOf(initialFollowing) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, canScrollForward) ->
                if (scrolling) {
                    val nowFollowing = !canScrollForward
                    if (nowFollowing != following) {
                        following = nowFollowing
                        onFollowingChanged(nowFollowing)
                    }
                }
            }
    }
    val tailLength = (transcript.lastOrNull() as? TranscriptItem.StreamingText)?.text?.length ?: 0
    val tailChunk = tailLength / 80
    LaunchedEffect(transcript.size, tailChunk) {
        if (!following) return@LaunchedEffect
        val last = listState.layoutInfo.totalItemsCount - 1
        if (last >= 0) {
            val visibleLast = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            if (visibleLast < last) {
                listState.scrollToItem(last)
            }
        }
    }
}
