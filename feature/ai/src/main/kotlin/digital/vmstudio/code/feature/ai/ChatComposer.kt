package digital.vmstudio.code.feature.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import digital.vmstudio.code.core.common.format.resolveDisplayName
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Source
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import digital.vmstudio.code.core.ai.model.AgentPermissionMode
import digital.vmstudio.code.core.ai.omniroute.OmniRouteModels
import digital.vmstudio.code.core.git.GitHubRepository
import digital.vmstudio.code.core.project.Project
import digital.vmstudio.code.core.ui.theme.VmTheme
import digital.vmstudio.code.core.voice.VoiceManager
import dagger.hilt.android.EntryPointAccessors

private fun AgentPermissionMode.changesThings(): Boolean =
    this == AgentPermissionMode.ACCEPT_EDITS || this == AgentPermissionMode.BYPASS

private fun AgentPermissionMode.chatLabel(): String = when (this) {
    AgentPermissionMode.PLAN -> "Plan only"
    AgentPermissionMode.ACCEPT_EDITS -> "Auto-edit"
    AgentPermissionMode.MANUAL -> "Ask first"
    AgentPermissionMode.BYPASS -> "Full auto"
}

@Stable
internal class ComposerTextState(initialText: String = "") {
    var text by mutableStateOf(initialText)
}

/** Flat, rounded input like Claude's: text on top, small pickers and send below. */
@Composable
internal fun ModernComposer(
    textState: ComposerTextState,
    enabled: Boolean,
    isRunning: Boolean,
    isStartingBackgroundRun: Boolean,
    permissionMode: AgentPermissionMode,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    squadPreset: digital.vmstudio.code.core.ai.model.AgentSquadPreset = digital.vmstudio.code.core.ai.model.AgentSquadPreset.FULL_STACK,
    onSquadPresetChange: (digital.vmstudio.code.core.ai.model.AgentSquadPreset) -> Unit = {},
    selectedModel: String,
    onModelChange: (String) -> Unit,
    omniModels: OmniRouteModels,
    isSyncingModels: Boolean,
    onSyncModels: () -> Unit,
    attachments: List<Uri>,
    onAttach: (Uri) -> Unit,
    onRemoveAttachment: (Uri) -> Unit,
    workingDirectory: String,
    onEditDirectory: () -> Unit,
    availableProjects: List<Project> = emptyList(),
    githubRepositories: List<GitHubRepository> = emptyList(),
    availableServers: List<ChatServerOption> = emptyList(),
    onPinGitHubRepo: ((GitHubRepository) -> Unit)? = null,
    onPinProject: ((Project) -> Unit)? = null,
    onRefreshGitHub: (() -> Unit)? = null,
    onSend: (String) -> Unit,
    onSendInBackground: (String, () -> Unit) -> Unit,
    onStop: () -> Unit,
    onOpenPreview: (() -> Unit)? = null,
    onOpenFiles: (() -> Unit)? = null,
    onTriggerCloudBuild: (() -> Unit)? = null,
    onOpenConnectors: (() -> Unit)? = null,
    agentToolsEnabled: Boolean = false,
    onAgentToolsEnabledChange: (Boolean) -> Unit = {},
    onOpenAntigravity: (() -> Unit)? = null,
    activeAntigravitySessionId: String? = null,
    onClearAntigravitySession: (() -> Unit)? = null,
    onDetach: (() -> Unit)? = null,
    focusRequester: FocusRequester? = null,
    lastUserPrompt: String? = null,
    onRecallLastPrompt: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    voiceManager: VoiceManager,
) {
    val spacing = VmTheme.spacing
    val canSend by remember(enabled, attachments, textState) {
        derivedStateOf { enabled && (textState.text.isNotBlank() || attachments.isNotEmpty()) }
    }
    val isInputBlank by remember(textState) {
        derivedStateOf { textState.text.isBlank() }
    }
    val showQuickActions by remember(textState) {
        derivedStateOf { textState.text.startsWith("/") || textState.text.endsWith("/") }
    }
    val haptic = LocalHapticFeedback.current
    var showMentionSheet by remember { mutableStateOf(false) }
    var showSwarmGuide by remember { mutableStateOf(false) }
    var showPromptLibrary by remember { mutableStateOf(false) }
    var lastClearedText by remember { mutableStateOf<String?>(null) }
    var showVoiceRefineChip by remember { mutableStateOf(false) }
    var voiceError by remember { mutableStateOf<String?>(null) }
    val isVoiceListening by voiceManager.isListening.collectAsState()
    val voiceTranscript by voiceManager.lastRecognizedText.collectAsState()

    // Detect if user is actively typing a mention (e.g. "@", "@web", @"My Proj")
    val activeMentionQuery by remember(textState) {
        derivedStateOf {
            val currentText = textState.text
            val lastAt = currentText.lastIndexOf('@')
            if (lastAt < 0 || (lastAt > 0 && !currentText[lastAt - 1].isWhitespace())) return@derivedStateOf null
            val afterAt = currentText.substring(lastAt + 1)
            if (afterAt.startsWith('"')) {
                val closingQuote = afterAt.indexOf('"', startIndex = 1)
                if (closingQuote >= 0) null else afterAt.drop(1)
            } else if (afterAt.any(Char::isWhitespace)) {
                null
            } else {
                afterAt
            }
        }
    }

    val context = LocalContext.current

    val startVoiceCapture: () -> Unit = {
        if (voiceManager.isListening.value) {
            voiceManager.stopListening()
        } else {
            voiceError = null
            voiceManager.startListening(
                onResult = { text ->
                    if (!text.isNullOrBlank()) {
                        textState.text = if (textState.text.isBlank()) text else "${textState.text} $text"
                        showVoiceRefineChip = true
                    }
                },
                onError = { error -> voiceError = error },
            )
        }
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startVoiceCapture()
        else voiceError = "Microphone permission is needed for voice input."
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = spacing.md, vertical = 2.dp),
    ) {
        if (isVoiceListening || !voiceError.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (isVoiceListening) Icons.Default.Mic else Icons.Default.Close,
                    contentDescription = null,
                    tint = if (isVoiceListening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = if (isVoiceListening) {
                        "Listening${voiceTranscript?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}"
                    } else {
                        voiceError.orEmpty()
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isVoiceListening) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = {
                        if (isVoiceListening) voiceManager.stopListening() else startVoiceCapture()
                    },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(if (isVoiceListening) "Stop" else "Try again")
                }
            }
        }

        // Attachments
        AttachmentChips(attachments = attachments, onRemove = onRemoveAttachment)

        // Voice-to-Task structuring chip after dictation
        if (showVoiceRefineChip && textState.text.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MentionChip(
                    label = "✨ Structure as Task",
                    icon = Icons.Default.AutoAwesome,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val raw = textState.text.trim()
                        val ctx = workingDirectory.ifBlank { "active workspace" }
                        textState.text = "Context: $ctx\nObjective: $raw\nRequirements: Inspect relevant files, implement cleanly, verify with tests/checks, and summarize changes."
                        showVoiceRefineChip = false
                    },
                )
                MentionChip(
                    label = "Dismiss",
                    icon = Icons.Default.Close,
                    onClick = { showVoiceRefineChip = false },
                )
            }
        }

        // Quick Slash Actions Bar (/preview, /files, /build, /test, /fix, /audit, /actions, /clear) - only when user types /
        if (showQuickActions) {
            val slashQuery = if (textState.text.startsWith("/") && !textState.text.contains(' ')) {
                textState.text.removePrefix("/").trim()
            } else ""
            val matchesSlash: (String) -> Boolean = { cmd ->
                slashQuery.isBlank() || cmd.removePrefix("/").contains(slashQuery, ignoreCase = true)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onOpenPreview != null && matchesSlash("/preview")) {
                    MentionChip(
                        label = "/preview",
                        icon = Icons.Default.Code,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenPreview()
                        },
                    )
                }
                if (onOpenFiles != null && matchesSlash("/files")) {
                    MentionChip(
                        label = "/files",
                        icon = Icons.Default.Folder,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenFiles()
                        },
                    )
                }
                if (onTriggerCloudBuild != null && matchesSlash("/build")) {
                    MentionChip(
                        label = "/build",
                        icon = Icons.Default.Build,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onTriggerCloudBuild()
                        },
                    )
                }
                if (matchesSlash("/test")) {
                    MentionChip(
                        label = "/test",
                        icon = Icons.Default.Check,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val cur = textState.text
                            val prefix = if (cur.startsWith("/") && !cur.contains(' ')) "" else if (cur.endsWith("/")) cur.dropLast(1) else cur
                            val updated = if (prefix.isBlank()) "Run all unit tests and report any failures with suggested fixes." else "$prefix Run unit tests and report failures."
                            textState.text = updated.trimStart()
                        },
                    )
                }
                if (matchesSlash("/fix")) {
                    MentionChip(
                        label = "/fix",
                        icon = Icons.Default.Build,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val cur = textState.text
                            val prefix = if (cur.startsWith("/") && !cur.contains(' ')) "" else if (cur.endsWith("/")) cur.dropLast(1) else cur
                            val updated = if (prefix.isBlank()) "Analyze recent errors or warnings and apply the minimal correct fix." else "$prefix Fix errors and apply minimal fix."
                            textState.text = updated.trimStart()
                        },
                    )
                }
                if (matchesSlash("/audit")) {
                    MentionChip(
                        label = "/audit",
                        icon = Icons.Default.Search,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            textState.text = "Audit this project for security, performance, stability, and production-readiness issues, and fix critical findings."
                        },
                    )
                }
                if (matchesSlash("/actions")) {
                    MentionChip(
                        label = "/actions",
                        icon = Icons.Default.Bolt,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            textState.text = "Check GitHub Actions workflows and recent CI runs using github_list_workflows and github_list_runs."
                        },
                    )
                }
                MentionChip(
                    label = "/review",
                    icon = Icons.Default.Source,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = textState.text
                        val prefix = if (cur.endsWith("/")) cur.dropLast(1) else cur
                        val updated = if (prefix.isBlank()) "Review uncommitted git changes for bugs, security vulnerabilities, and code quality." else "$prefix Review git changes."
                        textState.text = updated.trimStart()
                    },
                )
                MentionChip(
                    label = "/explain",
                    icon = Icons.Default.AutoAwesome,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = textState.text
                        val prefix = if (cur.endsWith("/")) cur.dropLast(1) else cur
                        val updated = if (prefix.isBlank()) "Explain how this architecture and data flow works step-by-step." else "$prefix Explain this code."
                        textState.text = updated.trimStart()
                    },
                )
                MentionChip(
                    label = "/diff",
                    icon = Icons.Default.Source,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = textState.text
                        textState.text = if (cur.endsWith("/")) cur.dropLast(1) + "@git-diff " else "$cur @git-diff ".trimStart()
                    },
                )
                MentionChip(
                    label = "/terminal",
                    icon = Icons.Default.Terminal,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = textState.text
                        textState.text = if (cur.endsWith("/")) cur.dropLast(1) + "@terminal " else "$cur @terminal ".trimStart()
                    },
                )
                MentionChip(
                    label = "/clear",
                    icon = Icons.Default.Close,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        textState.text = ""
                    },
                )
                if (isRunning && onDetach != null) {
                    MentionChip(
                        label = "/detach",
                        icon = Icons.Default.Schedule,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onDetach()
                        },
                    )
                }
            }
        }

        // Dynamic @ Mention Context Helper Bar
        val showMentions = activeMentionQuery != null
        if (showMentions) {
            val query = activeMentionQuery.orEmpty()
            val replaceAtTag: (String) -> Unit = { insertion ->
                val cur = textState.text
                val idx = cur.lastIndexOf('@')
                val beforeAt = if (idx >= 0) cur.substring(0, idx) else cur
                textState.text = "$beforeAt$insertion"
            }
            val matchingProjects = remember(availableProjects, query) {
                if (query.isBlank()) availableProjects.take(6)
                else availableProjects.filter { it.name.contains(query, ignoreCase = true) }.take(6)
            }
            val matchingRepos = remember(githubRepositories, query) {
                if (query.isBlank()) githubRepositories.take(6)
                else githubRepositories.filter { it.fullName.contains(query, ignoreCase = true) }.take(6)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val clusterTargets = listOf(
                    Triple("@vps", "Remote Cloud VPS", Icons.Default.Dns),
                    Triple("@phone", "This Phone / Termux", Icons.Default.PhoneAndroid),
                ).filter { (tag, name, _) ->
                    query.isBlank() || tag.removePrefix("@").contains(query, ignoreCase = true) || name.contains(query, ignoreCase = true)
                }

                clusterTargets.forEach { (tag, _, icon) ->
                    MentionChip(
                        label = tag,
                        icon = icon,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            replaceAtTag("$tag ")
                        },
                    )
                }

                matchingProjects.forEach { project ->
                    val insertText = if (project.name.contains(" ")) "@\"${project.name}\" " else "@${project.name} "
                    MentionChip(
                        label = "@${project.name}",
                        icon = Icons.Default.Folder,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            replaceAtTag(insertText)
                        },
                    )
                }

                matchingRepos.forEach { repo ->
                    val repoShortName = repo.fullName.substringAfterLast('/')
                    MentionChip(
                        label = "@$repoShortName",
                        icon = Icons.Default.Code,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            replaceAtTag("@${repo.fullName} ")
                        },
                    )
                }

                if (query.isBlank() || "swarm".contains(query, ignoreCase = true)) {
                    MentionChip(
                        label = "@swarm",
                        icon = Icons.Default.AutoAwesome,
                        onClick = { replaceAtTag("@swarm ") },
                    )
                }

                listOf(
                    Pair("@architect", Icons.Default.Code),
                    Pair("@research", Icons.Default.Search),
                    Pair("@coder", Icons.Default.Code),
                    Pair("@security", Icons.Default.Source),
                    Pair("@tester", Icons.Default.AutoAwesome),
                    Pair("@frontend", Icons.Default.Code),
                    Pair("@backend", Icons.Default.Terminal),
                ).filter { (tag, _) -> query.isNotBlank() && tag.removePrefix("@").contains(query, ignoreCase = true) }
                    .forEach { (tag, icon) ->
                        MentionChip(
                            label = tag,
                            icon = icon,
                            onClick = { replaceAtTag("$tag ") },
                        )
                    }

                if (query.isBlank() || "git-diff".contains(query, ignoreCase = true)) {
                    MentionChip(
                        label = "@git-diff",
                        icon = Icons.Default.Source,
                        onClick = { replaceAtTag("@git-diff ") },
                    )
                }
                if (query.isBlank() || "file".contains(query, ignoreCase = true)) {
                    MentionChip(
                        label = "@file",
                        icon = Icons.Default.Folder,
                        onClick = { replaceAtTag("@file: ") },
                    )
                }
                if (query.isBlank() || "terminal".contains(query, ignoreCase = true)) {
                    MentionChip(
                        label = "@terminal",
                        icon = Icons.Default.Terminal,
                        onClick = { replaceAtTag("@terminal ") },
                    )
                }
                if (query.isBlank() || "actions".contains(query, ignoreCase = true)) {
                    MentionChip(
                        label = "@actions",
                        icon = Icons.Default.Bolt,
                        onClick = { replaceAtTag("@actions ") },
                    )
                }
                if ((query.isBlank() || "connector".contains(query, ignoreCase = true) || "tools".contains(query, ignoreCase = true)) && onOpenConnectors != null) {
                    MentionChip(
                        label = "Connectors",
                        icon = Icons.Default.Extension,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenConnectors()
                        },
                    )
                }

                MentionChip(
                    label = "⋯ All",
                    icon = Icons.Default.Add,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        showMentionSheet = true
                    },
                )
            }
        }

        // Undo clear / Restore prompt banner
        if (!lastClearedText.isNullOrBlank() && isInputBlank) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Cleared draft: \"${lastClearedText?.take(22)}…\"",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                TextButton(
                    onClick = {
                        lastClearedText?.let { textState.text = it }
                        lastClearedText = null
                    },
                    modifier = Modifier.height(28.dp),
                ) {
                    Text("Restore & Edit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        var showDevToolsPills by remember { mutableStateOf(false) }

        // Minimal Gemini / Claude / VS Code Copilot top selector chips (Model, Context & Mode)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ModelPicker(
                selectedModel = selectedModel,
                omniModels = omniModels,
                isSyncing = isSyncingModels,
                enabled = !isRunning,
                onModelChange = onModelChange,
                onSync = onSyncModels,
            )
            run {
                val isGitHubContext = workingDirectory.startsWith("/github/")
                val contextLabel = if (isGitHubContext) {
                    "🐙 ${workingDirectory.removePrefix("/github/").trim('/')}"
                } else {
                    "📁 ${workingDirectory.trimEnd('/').substringAfterLast('/').ifBlank { "~" }}"
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (workingDirectory.isBlank()) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    } else if (isGitHubContext) {
                        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    border = BorderStroke(
                        1.dp,
                        if (workingDirectory.isBlank()) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                        } else if (isGitHubContext) {
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        },
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showMentionSheet = true
                        },
                ) {
                    Text(
                        text = if (workingDirectory.isBlank()) "Choose project" else contextLabel,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = when {
                            workingDirectory.isBlank() -> MaterialTheme.colorScheme.onPrimaryContainer
                            isGitHubContext -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        softWrap = false,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 156.dp)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            if (onOpenConnectors != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isRunning) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenConnectors()
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Default.Extension, contentDescription = null, modifier = Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("Connectors", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (agentToolsEnabled) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (agentToolsEnabled) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !isRunning) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAgentToolsEnabledChange(!agentToolsEnabled)
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        Icons.Default.Code,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = if (agentToolsEnabled) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (agentToolsEnabled) "Agent tools on" else "Agent tools off",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (agentToolsEnabled) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (permissionMode.changesThings()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = VmTheme.colors.warning.copy(alpha = 0.15f),
                ) {
                    Text(
                        text = "⚡ ${permissionMode.chatLabel()}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = VmTheme.colors.warning,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            if (squadPreset != digital.vmstudio.code.core.ai.model.AgentSquadPreset.FULL_STACK) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                ) {
                    Text(
                        text = "👥 ${squadPreset.title}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            // Quick Tools Toggle Pill (keeps canvas minimal like VS Code / Antigravity)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (showDevToolsPills) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, if (showDevToolsPills) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showDevToolsPills = !showDevToolsPills
                    },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Bolt,
                        contentDescription = "Toggle Quick Actions",
                        tint = if (showDevToolsPills) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = if (showDevToolsPills) "Actions ▴" else "Actions ▾",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (showDevToolsPills) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // Developer Agentic Quick Action Chips (Collapsible for minimal cockpit)
        if (showDevToolsPills) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 3.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            QuickActionPill(
                label = "💡 Recipes",
                icon = Icons.Default.AutoAwesome,
                color = Color(0xFFF59E0B),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    showPromptLibrary = true
                },
            )

            QuickActionPill(
                label = "Build APK",
                icon = Icons.Default.Bolt,
                color = Color(0xFF10B981),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (onTriggerCloudBuild != null) {
                        onTriggerCloudBuild()
                    } else {
                        textState.text = "/build x-codes"
                    }
                },
            )

            if (onOpenAntigravity != null) {
                QuickActionPill(
                    label = if (activeAntigravitySessionId != null) "Antigravity (${activeAntigravitySessionId.take(6)})" else "Antigravity Brain",
                    icon = Icons.Default.Bolt,
                    color = Color(0xFF818CF8),
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onOpenAntigravity()
                    },
                )
            }

            QuickActionPill(
                label = "Git Diff",
                icon = Icons.Default.Source,
                color = Color(0xFFF59E0B),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val cur = textState.text
                    textState.text = if (cur.isBlank()) "@git-diff " else "$cur @git-diff "
                },
            )

            QuickActionPill(
                label = "Run Tests",
                icon = Icons.Default.Check,
                color = Color(0xFF06B6D4),
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val cur = textState.text
                    textState.text = if (cur.isBlank()) "/test " else "$cur /test "
                },
            )
        }
    }

        // Active Antigravity Session Chip
        if (!activeAntigravitySessionId.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFF6366F1).copy(alpha = 0.2f),
                border = BorderStroke(1.dp, Color(0xFF818CF8).copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Default.Bolt, contentDescription = null, tint = Color(0xFF818CF8), modifier = Modifier.size(14.dp))
                        Text(
                            text = "Connected Antigravity Session: ${activeAntigravitySessionId.take(8)}…",
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    if (onClearAntigravitySession != null) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Detach session",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onClearAntigravitySession() },
                        )
                    }
                }
            }
        }

        // Sleek Capsule Input Pill (Isolated composition scope so typing doesn't recompose outer bars)
        ComposerInputCapsule(
            textState = textState,
            enabled = enabled,
            isRunning = isRunning,
            isStartingBackgroundRun = isStartingBackgroundRun,
            canSend = canSend,
            hasAttachments = attachments.isNotEmpty(),
            workingDirectory = workingDirectory,
            permissionMode = permissionMode,
            squadPreset = squadPreset,
            focusRequester = focusRequester,
            lastUserPrompt = lastUserPrompt,
            onAttach = onAttach,
            onEditDirectory = onEditDirectory,
            onPermissionModeChange = onPermissionModeChange,
            onSquadPresetChange = onSquadPresetChange,
            onOpenConnectors = onOpenConnectors,
            onOpenSwarmGuide = { showSwarmGuide = true },
            onOpenMentions = { showMentionSheet = true },
            onSend = onSend,
            onSendInBackground = onSendInBackground,
            onStop = onStop,
            onDetach = onDetach,
            onRecallLastPrompt = onRecallLastPrompt,
            onLaunchMic = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    startVoiceCapture()
                } else {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onClearedDraft = { lastClearedText = it },
        )
    }

    if (showMentionSheet) {
        ProjectMentionSheet(
            availableProjects = availableProjects,
            githubRepositories = githubRepositories,
            availableServers = availableServers,
            onSelectMention = { token ->
                val formatted = if (token.contains(" ")) "@\"$token\" " else "@$token "
                val cur = textState.text
                val updated = if (cur.isBlank()) {
                    formatted
                } else if (cur.endsWith("@")) {
                    cur.dropLast(1) + formatted
                } else if (cur.endsWith(" ")) {
                    cur + formatted
                } else {
                    "$cur $formatted"
                }
                textState.text = updated
                showMentionSheet = false
            },
            onPinGitHubRepo = onPinGitHubRepo,
            onPinProject = onPinProject,
            onRefreshGitHub = onRefreshGitHub,
            onOpenConnectors = onOpenConnectors,
            onDismiss = { showMentionSheet = false },
        )
    }

    if (showSwarmGuide) {
        SwarmGuideSheet(
            onSelectPrompt = { selectedPrompt ->
                textState.text = selectedPrompt
                showSwarmGuide = false
            },
            onDismiss = { showSwarmGuide = false },
        )
    }

    if (showPromptLibrary) {
        PromptLibrarySheet(
            onSelectRecipe = { selectedPrompt ->
                textState.text = selectedPrompt
                showPromptLibrary = false
            },
            onDismiss = { showPromptLibrary = false },
        )
    }

}

@Composable
private fun ComposerInputCapsule(
    textState: ComposerTextState,
    enabled: Boolean,
    isRunning: Boolean,
    isStartingBackgroundRun: Boolean,
    canSend: Boolean,
    hasAttachments: Boolean,
    workingDirectory: String,
    permissionMode: AgentPermissionMode,
    squadPreset: digital.vmstudio.code.core.ai.model.AgentSquadPreset,
    focusRequester: FocusRequester?,
    lastUserPrompt: String?,
    onAttach: (Uri) -> Unit,
    onEditDirectory: () -> Unit,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    onSquadPresetChange: (digital.vmstudio.code.core.ai.model.AgentSquadPreset) -> Unit,
    onOpenConnectors: (() -> Unit)?,
    onOpenSwarmGuide: () -> Unit,
    onOpenMentions: () -> Unit,
    onSend: (String) -> Unit,
    onSendInBackground: (String, () -> Unit) -> Unit,
    onStop: () -> Unit,
    onDetach: (() -> Unit)?,
    onRecallLastPrompt: (() -> Unit)?,
    onLaunchMic: () -> Unit,
    onClearedDraft: (String) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val currentText = textState.text

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ComposerPlusMenu(
                enabled = !isRunning,
                canSend = canSend && !isStartingBackgroundRun,
                isStartingBackgroundRun = isStartingBackgroundRun,
                folderName = workingDirectory.trimEnd('/').substringAfterLast('/').ifBlank { "Set folder" },
                permissionMode = permissionMode,
                squadPreset = squadPreset,
                onAttach = onAttach,
                onEditDirectory = onEditDirectory,
                onPermissionModeChange = onPermissionModeChange,
                onSquadPresetChange = onSquadPresetChange,
                onOpenConnectors = onOpenConnectors,
                onOpenSwarmGuide = onOpenSwarmGuide,
                onTriggerWebSearch = {
                    val trimmed = textState.text.trim()
                    textState.text = if (trimmed.startsWith("@web")) trimmed else "@web $trimmed".trim()
                },
                onTriggerPlan = {
                    val trimmed = textState.text.trim()
                    textState.text = if (trimmed.startsWith("/plan")) trimmed else "/plan $trimmed".trim()
                },
                onTriggerCompact = { textState.text = "/compact" },
                onSendInBackground = { onSendInBackground(textState.text) { textState.text = "" } },
            )

            TextField(
                value = currentText,
                onValueChange = { next ->
                    if (next.isNotBlank()) onClearedDraft("")
                    textState.text = next
                },
                enabled = enabled,
                placeholder = {
                    Text(
                        text = if (isRunning) "Queue follow-up task…" else "Ask anything, type / for commands, @ for files…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        maxLines = 1,
                    )
                },
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    disabledContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                ),
                maxLines = 6,
                textStyle = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .weight(1f)
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
            )

            if (currentText.isNotEmpty()) {
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClearedDraft(textState.text)
                        textState.text = ""
                    },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Clear input",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(Modifier.size(4.dp))
            }

            if (isRunning && currentText.isBlank()) {
                if (onDetach != null) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDetach()
                            }),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Schedule,
                                contentDescription = "Detach to background",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.size(4.dp))
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable(onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onStop()
                        }),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Stop,
                            contentDescription = "Stop",
                            tint = MaterialTheme.colorScheme.surface,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            } else if (currentText.isBlank() && !hasAttachments) {
                if (lastUserPrompt != null && onRecallLastPrompt != null) {
                    IconButton(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onRecallLastPrompt()
                        },
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Edit last prompt",
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(enabled = enabled) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenMentions()
                        },
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = "@",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(modifier = Modifier.size(4.dp))

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(enabled = enabled) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onLaunchMic()
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "Voice prompt",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else {
                Surface(
                    shape = CircleShape,
                    color = if (canSend) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable(enabled = canSend) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val raw = textState.text
                            if (raw.trim().equals("/detach", ignoreCase = true) && onDetach != null) {
                                textState.text = ""
                                onDetach()
                            } else {
                                val toSend = raw.ifBlank {
                                    if (hasAttachments) "Please inspect the attached file(s)." else ""
                                }
                                if (toSend.isNotBlank()) {
                                    textState.text = ""
                                    onSend(toSend)
                                }
                            }
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.ArrowUpward,
                            contentDescription = if (isRunning) "Queue task" else "Send",
                            tint = if (canSend) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComposerChip(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    icon: ImageVector? = null,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 110.dp),
        )
    }
}

@Composable
private fun MenuSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

/** The + menu: attach, folder, mode and background run, out of the way until needed. */
@Suppress("LongParameterList")
@Composable
private fun ComposerPlusMenu(
    enabled: Boolean,
    canSend: Boolean,
    isStartingBackgroundRun: Boolean,
    folderName: String,
    permissionMode: AgentPermissionMode,
    squadPreset: digital.vmstudio.code.core.ai.model.AgentSquadPreset = digital.vmstudio.code.core.ai.model.AgentSquadPreset.FULL_STACK,
    onAttach: (Uri) -> Unit,
    onEditDirectory: () -> Unit,
    onPermissionModeChange: (AgentPermissionMode) -> Unit,
    onSquadPresetChange: (digital.vmstudio.code.core.ai.model.AgentSquadPreset) -> Unit = {},
    onOpenConnectors: (() -> Unit)? = null,
    onOpenSwarmGuide: (() -> Unit)? = null,
    onTriggerWebSearch: (() -> Unit)? = null,
    onTriggerPlan: (() -> Unit)? = null,
    onTriggerCompact: (() -> Unit)? = null,
    onSendInBackground: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach(onAttach)
    }

    Box {
        IconButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.size(36.dp)) {
            if (isStartingBackgroundRun) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = "More options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Attach files") },
                leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                onClick = {
                    expanded = false
                    picker.launch("*/*")
                },
            )
            DropdownMenuItem(
                text = {
                    Column {
                        Text("Folder")
                        Text(
                            text = folderName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null) },
                onClick = {
                    expanded = false
                    onEditDirectory()
                },
            )
            if (onOpenConnectors != null) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("Connectors")
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                ) {
                                    Text(
                                        "MCP",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Text(
                                text = "Drive, Notion, WordPress, Slack, Figma",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Extension, contentDescription = null) },
                    onClick = {
                        expanded = false
                        onOpenConnectors()
                    },
                )
            }
            if (onOpenSwarmGuide != null) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("Agent Swarm Guide")
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(0xFFFFB74D).copy(alpha = 0.2f),
                                ) {
                                    Text(
                                        "PRO",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                        color = Color(0xFFFFB74D),
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Text(
                                text = "Orchestrate parallel specialist agents",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = Color(0xFFFFB74D)) },
                    onClick = {
                        expanded = false
                        onOpenSwarmGuide()
                    },
                )
            }
            DropdownMenuItem(
                text = {
                    Column {
                        Text("Send in background")
                        Text(
                            text = "Keeps running with the phone locked",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                leadingIcon = { Icon(Icons.Default.Schedule, contentDescription = null) },
                enabled = canSend,
                onClick = {
                    expanded = false
                    onSendInBackground()
                },
            )
            if (onTriggerWebSearch != null) {
                DropdownMenuItem(
                    text = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text("Web search")
                                Text(
                                    text = "Ground agent in live Google web search",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Language, contentDescription = null) },
                    onClick = {
                        expanded = false
                        onTriggerWebSearch()
                    },
                )
            }
            if (onTriggerPlan != null) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text("Architectural Plan (/plan)")
                            Text(
                                text = "Draft step-by-step design before code edits",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.Build, contentDescription = null, tint = Color(0xFF6366F1)) },
                    onClick = {
                        expanded = false
                        onTriggerPlan()
                    },
                )
            }
            if (onTriggerCompact != null) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text("Compact context (/compact)")
                            Text(
                                text = "Archive old turns, freeing 80% context window",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = Color(0xFF10B981)) },
                    onClick = {
                        expanded = false
                        onTriggerCompact()
                    },
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            MenuSectionLabel("Permission Mode")
            AgentPermissionMode.entries.forEach { mode ->
                val subtitle = when (mode) {
                    AgentPermissionMode.MANUAL -> "Safe for beginners · Asks before edits & commands"
                    AgentPermissionMode.ACCEPT_EDITS -> "Edits files automatically · Asks before commands"
                    AgentPermissionMode.PLAN -> "Plan-only mode · Proposes plan without touching code"
                    AgentPermissionMode.BYPASS -> "Hands-free autonomy · No approval prompts"
                }
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(mode.chatLabel(), fontWeight = FontWeight.SemiBold)
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    leadingIcon = {
                        if (mode == permissionMode) Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    },
                    onClick = {
                        expanded = false
                        onPermissionModeChange(mode)
                    },
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            MenuSectionLabel("Squad Role")
            digital.vmstudio.code.core.ai.model.AgentSquadPreset.entries.forEach { preset ->
                DropdownMenuItem(
                    text = { Text(preset.title) },
                    leadingIcon = {
                        if (preset == squadPreset) Icon(Icons.Default.Check, contentDescription = null)
                    },
                    onClick = {
                        expanded = false
                        onSquadPresetChange(preset)
                    },
                )
            }
        }
    }
}

/** Files picked for the next message, each removable before it is sent. */
@Composable
private fun AttachmentChips(attachments: List<Uri>, onRemove: (Uri) -> Unit) {
    if (attachments.isEmpty()) return
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(top = 4.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        attachments.forEach { uri ->
            val name = remember(uri) { attachmentName(context, uri) }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(start = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 140.dp),
                )
                IconButton(onClick = { onRemove(uri) }, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Remove $name",
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MentionChip(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            )
        }
    }
}

private fun attachmentName(context: Context, uri: Uri): String =
    uri.resolveDisplayName(context)

@Composable
private fun QuickActionPill(
    label: String,
    icon: ImageVector,
    color: Color,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp),
                color = color,
            )
        }
    }
}
