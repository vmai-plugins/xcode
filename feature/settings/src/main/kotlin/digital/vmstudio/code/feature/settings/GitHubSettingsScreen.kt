package digital.vmstudio.code.feature.settings

import android.content.Intent
import android.net.Uri
import digital.vmstudio.code.core.git.AndroidProjectKind
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import digital.vmstudio.code.core.git.codespacesUrl
import digital.vmstudio.code.core.git.GitHubConnectionDiagnostics
import digital.vmstudio.code.core.git.GitHubConnectionResult
import digital.vmstudio.code.core.ui.component.VmDialog
import digital.vmstudio.code.core.ui.theme.VmTheme

/**
 * High-tech GitHub Integration & Autonomous GitHub Actions CI/CD Dashboard.
 */
@Composable
fun GitHubSettingsScreen(
    onManageConnection: () -> Unit,
    modifier: Modifier = Modifier,
    onImportRepo: (url: String, branch: String) -> Unit = { _, _ -> },
    viewModel: GitHubSettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val tools: BuildToolsViewModel = hiltViewModel()
    val target = state.selectedRepo?.takeIf { state.hasToken }?.let { BuildScope(state.username, it) }
    val owner = LocalLifecycleOwner.current
    val primary = state.workflows.singleOrNull { it.path in state.apkWorkflows }
    val currentRun = primary?.let { wf ->
        state.workflowRuns.firstOrNull { it.workflowId == wf.id && it.headBranch == target?.repo?.defaultBranch }
    }
    val selected = state.workflowRuns.find { it.id == state.selectedRunId }
    val android = state.apkWorkflows.isNotEmpty() || state.androidKind == AndroidProjectKind.FLUTTER ||
        state.androidKind == AndroidProjectKind.ROOT_GRADLE
    val review = selected ?: currentRun ?: state.workflowRuns.take(5).firstOrNull { it.conclusion == "failure" }
    LaunchedEffect(target, review?.id, review?.updatedAt, review?.conclusion, state.isLoadingActions) {
        tools.bind(target)
        if (target != null && review != null && !state.isLoadingActions && (android || review.conclusion == "failure")) {
            tools.inspect(target, review)
        }
    }
    val running = state.workflowRuns.any { it.status in setOf("queued", "in_progress", "waiting", "requested", "pending") }
    LaunchedEffect(target, running, owner) {
        if (target != null && running) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.watchRuns(target.repo)
        }
    }
    if (target != null) DownloadDialogs(target, tools)
    val context = LocalContext.current
    var showRepositoryPicker by remember { mutableStateOf(false) }
    if (showRepositoryPicker) {
        GitHubRepositoryPicker(
            repositories = state.repositories,
            onDismiss = { showRepositoryPicker = false },
            onSelect = {
                showRepositoryPicker = false
                viewModel.selectRepository(it)
            },
        )
    }
    var syncingProject by remember { mutableStateOf<PhoneClonedProject?>(null) }
    var commitMessageInput by remember { mutableStateOf("Update files via X-Codes on phone") }

    LaunchedEffect(Unit) {
        viewModel.loadPhoneProjects(context)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(24.dp),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        state.username?.let { "@$it" } ?: if (state.hasToken) "GitHub account" else "Connect GitHub",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            state.hasToken && state.repositoriesIncomplete -> "Partial results · ${state.repositories.size} repositories"
                            state.hasToken && state.error != null && state.repositories.isEmpty() -> "Could not load repositories"
                            state.hasToken -> "${state.repositories.size} repositories"
                            else -> "Sign in to browse your repositories and workflows."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.hasToken && (state.repositoriesIncomplete || state.error != null)) {
                        if (state.error != null) Text(state.error.orEmpty(), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = viewModel::loadRepositories) { Text("Retry repository sync") }
                    }
                    Button(onClick = onManageConnection, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.hasToken) "Manage connection" else "Connect GitHub")
                    }
                }
            }
        }

        if (state.hasToken && state.repositories.isNotEmpty()) {
            item {
                OutlinedButton(
                    onClick = { showRepositoryPicker = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        state.selectedRepo?.fullName ?: "Choose repository",
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Choose repository")
                }
            }
        }

        val androidTarget = state.selectedRepo
        if (state.hasToken && androidTarget != null) {
            item {
                val workflow = primary
                val latest = currentRun
                val canBuild = !state.isLoading && !state.isLoadingActions && workflow != null
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (state.androidKind == AndroidProjectKind.FLUTTER) "Flutter · Android APK" else "Android APK",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            when {
                                state.isLoadingActions -> "Checking repository…"
                                workflow != null -> "${workflow.name} · ${androidTarget.defaultBranch}"
                                state.apkWorkflows.size > 1 -> "Choose an APK workflow below."
                                state.androidKind == null -> "Could not verify build files. Refresh to try again."
                                state.androidKind == AndroidProjectKind.NONE -> "No Android app or manual APK workflow recognized."
                                else -> "Android app found. No verified APK workflow can run without inputs."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (latest != null && !state.isLoadingActions) {
                            Text(
                                "Latest run #${latest.runNumber} · ${latest.conclusion ?: latest.status.replace('_', ' ')}",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (latest.conclusion == "failure") MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (latest != null && target != null && !state.isLoadingActions) {
                            RunActions(target, latest, tools)
                        }
                        if (workflow != null) {
                            Button(
                                enabled = canBuild,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    viewModel.triggerBuild(
                                        workflowFileName = workflow.path.substringAfterLast('/'),
                                        repo = androidTarget.fullName,
                                        branch = androidTarget.defaultBranch,
                                    ) { _, message -> Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
                                },
                            ) { Text(if (state.isLoading) "Dispatching…" else "Build APK") }
                        }
                        if (target != null && android) {
                            BuildToolsPanel(target, tools, state.signingReferences)
                        }
                    }
                }
            }
        }
        // --- 3. Live GitHub Actions CI/CD Dashboard Card ---
        val selectedRepo = state.selectedRepo
        if (state.hasToken && selectedRepo != null) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    "GitHub Actions Pipelines",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            IconButton(
                                onClick = { viewModel.loadActionsForRepo(selectedRepo.fullName) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                if (state.isLoadingActions) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = "Refresh",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        state.actionsMessage?.let { message ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "Could not load Actions data",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    Text(
                                        text = message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                    androidx.compose.material3.TextButton(
                                        onClick = { viewModel.loadActionsForRepo(selectedRepo.fullName) },
                                        enabled = !state.isLoadingActions,
                                    ) { Text("Retry") }
                                }
                            }
                        }

                        // Workflows section
                        if (state.workflows.isEmpty() && !state.isLoadingActions && state.actionsMessage == null) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        "No GitHub Actions workflows configured in ${selectedRepo.fullName}.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (state.androidKind == AndroidProjectKind.ROOT_GRADLE) Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                viewModel.createDefaultAndroidWorkflow(selectedRepo.fullName) { _, msg ->
                                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                                }
                                            },
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(vertical = 10.dp),
                                        ) {
                                            Text(
                                                "⚡ Add Android CI/CD Workflow (.github/workflows/android.yml)",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                            )
                                        }
                                    } else {
                                        Text(
                                            text = when (state.androidKind) {
                                                AndroidProjectKind.FLUTTER -> "Add a Flutter workflow with workflow_dispatch and flutter build apk."
                                                AndroidProjectKind.NONE -> "Configure a workflow for this project’s build system."
                                                else -> "Could not verify Android build files. Check repository access and refresh."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            Text(
                                "Configured Workflows (${state.workflows.size})",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            state.workflows.forEach { wf ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = wf.name,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = wf.path,
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (wf.path in state.dispatchableWorkflows && state.apkWorkflows.singleOrNull() != wf.path) Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable(enabled = !state.isLoading && !state.isLoadingActions) {
                                                    viewModel.triggerBuild(
                                                        workflowFileName = wf.path.substringAfterLast('/'),
                                                        repo = selectedRepo.fullName,
                                                    ) { _, msg ->
                                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                                    }
                                                },
                                        ) {
                                            Text(
                                                if (wf.path in state.apkWorkflows) "Build APK" else "Run",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Recent Runs section
                        if (state.workflowRuns.isNotEmpty()) {
                            Text(
                                "Recent Execution Runs (${state.workflowRuns.size})",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            state.workflowRuns.take(5).forEach { run ->
                                val isInspected = state.selectedRunId == run.id
                                val statusColor = when (run.conclusion) {
                                    "success" -> Color(0xFF10B981)
                                    "failure" -> Color(0xFFEF4444)
                                    else -> if (run.status == "in_progress") Color(0xFF3B82F6) else Color(0xFFF59E0B)
                                }
                                val statusText = run.conclusion ?: run.status

                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border = BorderStroke(1.dp, if (isInspected) MaterialTheme.colorScheme.primary else Color.Transparent),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            if (isInspected) {
                                                viewModel.clearInspectedRun()
                                            } else {
                                                viewModel.inspectRun(selectedRepo.fullName, run.id)
                                            }
                                        },
                                ) {
                                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(statusColor),
                                                )
                                                Text(
                                                    text = "#${run.runNumber} ${run.displayTitle}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Surface(
                                                    shape = RoundedCornerShape(12.dp),
                                                    color = statusColor.copy(alpha = 0.15f),
                                                ) {
                                                    Text(
                                                        text = statusText,
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                        fontWeight = FontWeight.Bold,
                                                        color = statusColor,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    )
                                                }
                                                Icon(
                                                    imageVector = if (isInspected) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        }

                                        // Branch & Event
                                        Text(
                                            text = "Branch: ${run.headBranch} • Event: ${run.event}",
                                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )

                                        if (target != null && run.id != currentRun?.id &&
                                            (isInspected || review?.id == run.id)) {
                                            RunActions(target, run, tools)
                                        }

                                        if (isInspected && run.runNumber.toLong() == tools.downloadRun && target != null &&
                                            tools.matches(target) && android) {
                                            tools.notice?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                                            tools.saved?.let { apk ->
                                                Text(tools.profile.check(apk.appId, apk.signer, apk.debug),
                                                    style = MaterialTheme.typography.bodySmall)
                                            }
                                        }

                                        // Inspected Job Steps
                                        AnimatedVisibility(visible = isInspected) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 6.dp)
                                                    .background(
                                                        MaterialTheme.colorScheme.surfaceContainerLowest,
                                                        RoundedCornerShape(8.dp),
                                                    )
                                                    .padding(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                if (state.selectedRunJobs.isEmpty()) {
                                                    Text(
                                                        "Loading run steps...",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                } else {
                                                    state.selectedRunJobs.forEach { job ->
                                                        Text(
                                                            "Job: ${job.name} (${job.conclusion ?: job.status})",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            fontWeight = FontWeight.Bold,
                                                            color = MaterialTheme.colorScheme.onSurface,
                                                        )
                                                        job.steps.forEach { step ->
                                                            val stepColor = if (step.conclusion == "success") Color(0xFF10B981) else if (step.conclusion == "failure") Color(0xFFEF4444) else MaterialTheme.colorScheme.onSurfaceVariant
                                                            Row(
                                                                modifier = Modifier.fillMaxWidth().padding(start = 8.dp),
                                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                            ) {
                                                                Text(
                                                                    text = "${step.number}. ${step.name}",
                                                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                                                                    color = MaterialTheme.colorScheme.onSurface,
                                                                    maxLines = 1,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    modifier = Modifier.weight(1f),
                                                                )
                                                                Text(
                                                                    text = step.conclusion ?: step.status,
                                                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                                                                    fontWeight = FontWeight.Bold,
                                                                    color = stepColor,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                Spacer(Modifier.height(4.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                ) {
                                                    if (run.status == "in_progress" || run.status == "queued") {
                                                        Surface(
                                                            shape = RoundedCornerShape(6.dp),
                                                            color = Color(0xFFEF4444).copy(alpha = 0.15f),
                                                            modifier = Modifier
                                                                .weight(1f)
                                                                .clip(RoundedCornerShape(6.dp))
                                                                .clickable {
                                                                    viewModel.cancelWorkflowRun(selectedRepo.fullName, run.id) { _, msg ->
                                                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                                    }
                                                                },
                                                        ) {
                                                            Text(
                                                                text = "Cancel Run",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = Color(0xFFEF4444),
                                                                textAlign = TextAlign.Center,
                                                                modifier = Modifier.padding(vertical = 6.dp),
                                                            )
                                                        }
                                                    } else {
                                                        Surface(
                                                            shape = RoundedCornerShape(6.dp),
                                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                                                            modifier = Modifier
                                                                .weight(1f)
                                                                .clip(RoundedCornerShape(6.dp))
                                                                .clickable {
                                                                    viewModel.rerunWorkflowRun(selectedRepo.fullName, run.id) { _, msg ->
                                                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                                                    }
                                                                },
                                                        ) {
                                                            Text(
                                                                text = "Re-run",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                textAlign = TextAlign.Center,
                                                                modifier = Modifier.padding(vertical = 6.dp),
                                                            )
                                                        }
                                                    }

                                                    Surface(
                                                        shape = RoundedCornerShape(6.dp),
                                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                                        modifier = Modifier
                                                            .weight(1.5f)
                                                            .clip(RoundedCornerShape(6.dp))
                                                            .clickable {
                                                                try {
                                                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(run.htmlUrl))
                                                                    context.startActivity(intent)
                                                                } catch (_: Exception) {
                                                                    Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
                                                                }
                                                            },
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(vertical = 6.dp),
                                                            horizontalArrangement = Arrangement.Center,
                                                            verticalAlignment = Alignment.CenterVertically,
                                                        ) {
                                                            Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(12.dp))
                                                            Spacer(Modifier.width(4.dp))
                                                            Text("View on GitHub", style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- 4.5 Phone Memory Repositories (1-Tap Sync to GitHub) ---
        if (state.phoneProjects.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "📱 Phone Memory Repositories (${state.phoneProjects.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        "Zero VPS Storage",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }

            items(state.phoneProjects, key = { it.directory.absolutePath }) { project ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    project.repoFullName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "📁 ${project.folderName} • branch: ${project.branch}",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            if (project.pendingChangesCount > 0) {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFFF59E0B).copy(alpha = 0.18f),
                                    border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.5f)),
                                ) {
                                    Text(
                                        "⚡ ${project.pendingChangesCount} modified",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFFD97706),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = Color(0xFF10B981).copy(alpha = 0.15f),
                                    border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.4f)),
                                ) {
                                    Text(
                                        "✓ Clean",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF059669),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        syncingProject = project
                                        commitMessageInput = "Update ${project.pendingChangesCount} file(s) via X-Codes on phone"
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        "🚀 Sync to GitHub",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        viewModel.loadPhoneProjects(context)
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        "Refresh",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // --- 5. Repositories List with Zero-Clone & Codespaces ---
        if (state.repositories.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Your Repositories (${state.repositories.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            items(state.repositories, key = { it.fullName }) { repo ->
                val isSelected = repo.fullName == state.selectedRepo?.fullName
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(
                        1.dp,
                        if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Folder,
                                contentDescription = null,
                                tint = if (isSelected) MaterialTheme.colorScheme.primary else Color(0xFF6366F1),
                                modifier = Modifier.size(20.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = repo.fullName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = repo.description?.takeUnless { it.isBlank() || it.equals("null", ignoreCase = true) } ?: "Default branch: ${repo.defaultBranch}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        viewModel.selectRepository(repo)
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        if (isSelected) "✓ CI/CD Target" else "Select Target",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }

                            val isCloningThis = state.cloningRepoName == repo.fullName
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                                modifier = Modifier
                                    .weight(1.1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !isCloningThis) {
                                        viewModel.cloneToPhone(repo, context) { _, message ->
                                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                                        }
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        if (isCloningThis) "Downloading..." else "📱 Clone to Phone",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .weight(0.9f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        onImportRepo(repo.cloneUrl, repo.defaultBranch)
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        "VPS Clone",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .weight(0.9f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        try {
                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(repo.codespacesUrl()))
                                            context.startActivity(intent)
                                        } catch (_: Exception) {
                                            Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                ) {
                                    Text(
                                        "Codespaces",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                        }

                        if (state.cloningRepoName == repo.fullName) {
                            Spacer(Modifier.height(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                Text(
                                    text = state.cloneProgressMessage ?: "Cloning to phone memory...",
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (syncingProject != null) {
        val target = syncingProject
        if (target == null) return
        VmDialog(
            title = "Sync to GitHub",
            confirmLabel = if (state.isSyncingPhoneProject) "Syncing..." else "Commit & Push",
            confirmEnabled = !state.isSyncingPhoneProject,
            onDismiss = { if (!state.isSyncingPhoneProject) syncingProject = null },
            onConfirm = {
                viewModel.syncPhoneProject(target, commitMessageInput, context) { success, msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    if (success || msg.contains("file list changed", ignoreCase = true)) syncingProject = null
                }
            },
        ) {
            Text(
                "${target.repoFullName} · ${target.branch}",
                style = MaterialTheme.typography.titleSmall,
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                items(target.changes, key = { it.relativePath }) { change ->
                    Text(
                        "${change.type.name.lowercase()}  ${change.relativePath}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = commitMessageInput,
                onValueChange = { commitMessageInput = it },
                label = { Text("Commit Message") },
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            if (state.isSyncingPhoneProject) {
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        state.phoneSyncProgressMessage ?: "Pushing commits to GitHub...",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun GitHubRepositoryPicker(
    repositories: List<GitHubRepo>,
    onDismiss: () -> Unit,
    onSelect: (GitHubRepo) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val visible = remember(query, repositories) {
        repositories.filter { it.fullName.contains(query.trim(), ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose repository") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search repositories") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (visible.isEmpty()) Text("No matching repositories")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(visible, key = { it.fullName }) { repo ->
                        Column(
                            Modifier.fillMaxWidth().clickable { onSelect(repo) }.padding(vertical = 12.dp),
                        ) {
                            Text(repo.fullName, style = MaterialTheme.typography.bodyMedium)
                            Text(repo.defaultBranch, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
