package digital.vmstudio.code.feature.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.TextButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import digital.vmstudio.code.core.ai.background.BackgroundRun
import digital.vmstudio.code.core.ai.background.BackgroundRunOutcome
import digital.vmstudio.code.core.ui.component.VmButton
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.delay
import digital.vmstudio.code.core.ui.component.VmButtonStyle
import digital.vmstudio.code.core.ui.component.VmDialog
import digital.vmstudio.code.core.ui.theme.VmTheme

/**
 * Minimal, clean dialog to inspect and edit the working directory.
 */
@Composable
internal fun EditDirectoryDialog(
    currentDirectory: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(currentDirectory) }

    VmDialog(
        title = "Server Project Path",
        onDismiss = onDismiss,
        confirmLabel = "Save Directory",
        onConfirm = { onConfirm(text.trim()) },
        confirmEnabled = text.isNotBlank(),
        icon = Icons.Default.Folder,
    ) {
        Text(
            text = "The AI agent executes commands, runs audits, and edits source code " +
                "inside this remote directory.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("Absolute Remote Directory") },
            singleLine = true,
            textStyle = VmTheme.code.mono,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        )
    }
}

/** Empty state: a greeting, cluster asset toggles, and starting points. */
@Composable
internal fun EmptyChatHero(
    workingDirectory: String,
    currentServerId: String? = null,
    availableServers: List<ChatServerOption> = emptyList(),
    onSuggestionClick: (String) -> Unit,
    onSelectProjectClick: () -> Unit = {},
    onSelectTargetServer: ((String) -> Unit)? = null,
    onOpenServerPicker: (() -> Unit)? = null,
    onOpenChatHistory: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val spacing = VmTheme.spacing
    val isGeneral = workingDirectory.isBlank()

    val dirName = remember(workingDirectory) {
        workingDirectory.trimEnd('/').substringAfterLast('/', "")
            .ifBlank { "General workspace" }
    }
    val greeting = remember {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        when (hour) {
            in 5..11 -> "Good morning"
            in 12..17 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    val activeServer = availableServers.firstOrNull { it.id == currentServerId }
    val activeTargetLabel = activeServer?.name ?: "This Phone (Local Storage)"
    val selectableTargets = availableServers.take(4)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // --- Obsidian Developer IDE Engine Mark ---
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(
                width = 1.dp,
                brush = Brush.linearGradient(listOf(Color(0xFF6366F1), Color(0xFF38BDF8))),
            ),
            modifier = Modifier.size(64.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = "XC",
                    style = VmTheme.code.mono.copy(
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    ),
                )
            }
        }

        Text(
            text = "$greeting! What would you like to build?",
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )

        if (selectableTargets.isNotEmpty() && onSelectTargetServer != null) {
            Row(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 8.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                selectableTargets.forEach { target ->
                    val isSelected = target.id == currentServerId ||
                        (currentServerId == null && target.id == "local")
                    val accent = target.toTargetVisual().color
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) accent.copy(alpha = 0.22f) else accent.copy(alpha = 0.08f),
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) accent else accent.copy(alpha = 0.35f),
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectTargetServer(target.id) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(accent),
                            )
                            Text(
                                text = target.name,
                                style = VmTheme.code.mono.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = accent,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        Text(
            text = if (isGeneral) "Target: $activeTargetLabel" else "Target: $activeTargetLabel · $dirName",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 14.dp),
        )

        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onOpenServerPicker != null) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClick = onOpenServerPicker)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Dns,
                            contentDescription = null,
                            tint = Color(0xFF38BDF8),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Servers",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            // Prominent interactive project switcher in empty chat
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .clickable(onClick = onSelectProjectClick)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (isGeneral) "Select Project" else "Switch Project",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (onOpenChatHistory != null) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .clickable(onClick = onOpenChatHistory)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "History",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.size(18.dp))

        val actions = when {
            workingDirectory.startsWith("/github/") -> listOf(
                "Map repository" to "Inspect the selected repository. Summarize its entry points and build instructions, with file references.",
                "Plan a change" to "Inspect the selected repository and help me plan a focused change. Include likely files and verification steps. Leave files unchanged.",
            )
            workingDirectory.isNotBlank() && workingDirectory != "/" && workingDirectory != "/workspace" -> listOf(
                "Review changes" to "Inspect Git status and the current diff. Report actionable findings with file references and leave files unchanged.",
                "Run checks" to "Find the repository's documented checks and run the relevant ones. Report the commands, their outcomes, and anything you could not verify.",
                "Plan a fix" to "Inspect the workspace and help me identify the smallest fix. State which files are involved and how to verify it. Leave files unchanged.",
            )
            else -> listOf(
                "Plan a task" to "Help me turn a coding request into a plan with a clear success condition. Ask for the workspace or task details you need.",
                "Explain an error" to "Help me diagnose an error. Ask me to paste its output and tell me which surrounding details will help.",
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            actions.forEach { (label, prompt) ->
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .clickable { onSuggestionClick(prompt) },
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun GatewayStatus(
    state: AgentChatUiState,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val health = state.health ?: return
    if (health.isAvailable && health.isAuthenticated) return

    var showDetails by remember { mutableStateOf(false) }
    androidx.compose.material3.TextButton(onClick = { showDetails = true }) {
        Icon(
            imageVector = Icons.Default.WarningAmber,
            contentDescription = null,
            tint = VmTheme.colors.warning,
            modifier = Modifier.size(16.dp),
        )
        Text("Gateway status", modifier = Modifier.padding(start = 6.dp))
    }
    if (showDetails) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text("OmniRoute connection") },
            text = { Text(health.diagnosis ?: "Check the gateway address and API key in Settings.") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    showDetails = false
                    onOpenSettings()
                }) { Text("Gateway settings") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = {
                    showDetails = false
                    onRetry()
                }) { Text("Retry") }
            },
        )
    }
}

/**
 * Detached runs for this project.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatRunPanel(
    target: String,
    folder: String,
    branch: String?,
    status: String?,
    queuedCount: Int,
    serverId: String?,
    runs: List<BackgroundRun>,
    showVpsRuns: Boolean,
    runsUnavailable: Boolean,
    timelineRunId: String?,
    onTimelineSelected: (String?) -> Unit,
    memory: digital.vmstudio.code.core.ai.background.ProjectMemory?,
    onOpenDashboard: () -> Unit,
    onDismiss: () -> Unit,
    onReview: (() -> Unit)?,
    onVerify: (() -> Unit)?,
    onChangeBranch: ((String) -> Unit)?,
    loadLogs: suspend (String) -> VmResult<String>,
    onStop: (String) -> Unit,
    onRefresh: () -> Unit,
) {
    var editingBranch by remember { mutableStateOf(false) }
    var branchInput by remember(branch) { mutableStateOf(branch.orEmpty()) }
    val selectedRun = runs.firstOrNull { it.id == timelineRunId }
    val selectedRunId = selectedRun?.id
    var logRetry by remember { mutableStateOf(0) }
    var timeline by remember(serverId, folder, branch, selectedRunId, selectedRun?.conversationId) { mutableStateOf<String?>(null) }
    var logError by remember(serverId, folder, branch, selectedRunId, selectedRun?.conversationId) { mutableStateOf<VmError?>(null) }
    LaunchedEffect(serverId, folder, branch, selectedRunId, selectedRun?.conversationId, selectedRun?.outcome, logRetry) {
        val run = selectedRun ?: return@LaunchedEffect
        val id = run.id ?: return@LaunchedEffect
        do {
            when (val result = loadLogs(id)) {
                is VmResult.Success -> {
                    timeline = result.value
                    logError = null
                }
                is VmResult.Failure -> logError = result.error
            }
            val needsRefresh = run.isRunning || run.isBlocked || logError != null
            if (needsRefresh) delay(15_000)
        } while (needsRefresh)
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Run details", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onOpenDashboard) { Text("All agents") }
            }
            Text(target, style = MaterialTheme.typography.titleMedium)
            if (folder.isNotBlank()) Text(folder, style = MaterialTheme.typography.bodyMedium)
            branch?.let { Text("Branch · $it", style = MaterialTheme.typography.bodyMedium) }
            Text(status ?: "No active run", style = MaterialTheme.typography.bodyMedium)
            if (queuedCount > 0) Text("$queuedCount queued", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                onVerify?.let { TextButton(onClick = it) { Text("Verify folder") } }
                onReview?.let { TextButton(onClick = it) { Text("Review") } }
                if (onChangeBranch != null) TextButton(onClick = { editingBranch = !editingBranch }) { Text("Branch") }
            }
            if (memory != null && (!folder.startsWith("/github/") || !branch.isNullOrBlank())) {
                androidx.compose.runtime.key(serverId, folder, branch) {
                    ProjectMemoryEditor(memory, serverId, folder, branch)
                }
            }
            if (editingBranch && onChangeBranch != null) {
                OutlinedTextField(
                    value = branchInput,
                    onValueChange = { branchInput = it },
                    label = { Text("Branch for a new chat") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                TextButton(
                    onClick = { onChangeBranch(branchInput) },
                    enabled = branchInput.trim().let { it.isNotEmpty() && it != "HEAD" && it != branch },
                ) { Text("Start new chat") }
            }
            if (showVpsRuns || runs.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("VPS background runs", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        onRefresh()
                        logRetry++
                    }) { Icon(Icons.Default.Refresh, "Refresh runs") }
                }
                if (runsUnavailable) {
                    Text(
                        if (runs.isEmpty()) "Couldn’t reach the VPS run history. Retrying…"
                        else "Reconnecting… Showing the last confirmed statuses.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (runs.isEmpty()) {
                    Text("No VPS runs found.", style = MaterialTheme.typography.bodySmall)
                }
                runs.forEach { run ->
                    val id = run.id ?: return@forEach
                    val runStatus = when (run.outcome) {
                        BackgroundRunOutcome.BLOCKED -> "Needs attention"
                        BackgroundRunOutcome.FAILED -> "Failed"
                        BackgroundRunOutcome.CRASHED -> "Crashed"
                        BackgroundRunOutcome.STOPPED -> "Stopped"
                        BackgroundRunOutcome.RUNNING -> "Running"
                        BackgroundRunOutcome.SUCCEEDED -> "Completed"
                        BackgroundRunOutcome.ENDED -> "Ended · result unavailable"
                        BackgroundRunOutcome.UNKNOWN -> "Status unavailable"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(run.name ?: id, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOfNotNull(
                                    runStatus,
                                    id,
                                    run.workspaceBranch,
                                    "Workspace run".takeIf { run.conversationId == null },
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(onClick = { onTimelineSelected(if (selectedRunId == id) null else id) }) {
                            Text(if (selectedRunId == id) "Hide" else "Timeline")
                        }
                        if (!runsUnavailable && (run.isRunning || run.isBlocked)) {
                            IconButton(onClick = { onStop(id) }) { Icon(Icons.Default.Stop, "Stop run") }
                        }
                    }
                    if (selectedRunId == id) {
                        timeline?.let { output ->
                            SelectionContainer {
                                Text(output.ifBlank { "No output yet." }, style = VmTheme.code.mono)
                            }
                        }
                        val error = logError
                        if (error != null) {
                            Text(error.summary, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = { logRetry++ }) { Text("Retry timeline") }
                        } else if (timeline == null) {
                            Text("Loading timeline…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Antigravity-style Queued Tasks Shelf:
 * Sits right above the composer when tasks are queued while an agent is running.
 * Allows mid-flight steering ("Steer Now") or discarding.
 */
/**
 * Antigravity-style Queued Tasks Shelf:
 * Clean, dark rounded pill card matching Google Antigravity mobile UI:
 * "Queued Messages (count) | Sends after agent finishes working ⌄"
 * Individual items with prompt preview, arrow forward (steer now), edit, and trash icon.
 */
@Composable
internal fun QueuedTasksShelf(
    queued: List<QueuedMessage>,
    onSteerNow: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (queued.isEmpty()) return
    val spacing = VmTheme.spacing
    var expanded by remember { mutableStateOf(true) }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.md, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Queued Messages",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = queued.size.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "Sends after agent finishes working",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            if (expanded) {
                Spacer(modifier = Modifier.size(8.dp))
                queued.forEachIndexed { index, item ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "#${index + 1}",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(
                            text = item.prompt,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { onSteerNow(item.id) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = "Steer Now",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = { onRemove(item.id) },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Remove",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}


