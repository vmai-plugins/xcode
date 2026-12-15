package digital.vmstudio.code.background

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.background.BackgroundRunOutcome
import digital.vmstudio.code.core.ai.background.RunInboxEntry
import digital.vmstudio.code.core.ai.background.RunInboxStore
import digital.vmstudio.code.core.common.format.formatRelativeTime
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.sftp.fs.RemoteFileSystem
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

internal data class RunInboxUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val entries: List<RunInboxEntry> = emptyList(),
    val serverNames: Map<String, String> = emptyMap(),
    val failedServers: List<String> = emptyList(),
    val historyError: String? = null,
)

@HiltViewModel
internal class RunInboxViewModel @Inject constructor(
    private val inbox: RunInboxStore,
    servers: ServerRepository,
) : ViewModel() {
    private val refreshing = MutableStateFlow(false)
    private val failedServers = MutableStateFlow<List<String>>(emptyList())
    private val vpsServers = servers.servers.map { profiles ->
        profiles.filterNot { RemoteFileSystem.isLocalServer(it.id) }
    }

    val state = combine(inbox.entries, vpsServers, refreshing, failedServers) { entries, knownServers, active, failed ->
        RunInboxUiState(
            loading = false,
            refreshing = active,
            entries = (entries as? VmResult.Success)?.value.orEmpty(),
            serverNames = knownServers.associate { it.id to it.name },
            failedServers = failed,
            historyError = (entries as? VmResult.Failure)?.error?.summary,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RunInboxUiState())

    fun refresh() {
        if (!refreshing.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                failedServers.value = emptyList()
                val limit = Semaphore(3)
                val targets = vpsServers.first()
                failedServers.value = targets.map { server ->
                    async {
                        limit.withPermit {
                            server.name.takeIf { inbox.inspect(server.id) is VmResult.Failure }
                        }
                    }
                }.awaitAll().filterNotNull()
            } finally {
                refreshing.value = false
            }
        }
    }
}

private enum class RunInboxFilter(val title: String) {
    ATTENTION("Needs attention"),
    BLOCKED("Blocked"),
    FAILED("Failed"),
    ALL("All runs");

    fun accepts(entry: RunInboxEntry): Boolean = when (this) {
        ATTENTION -> entry.needsAttention
        BLOCKED -> entry.outcome == BackgroundRunOutcome.BLOCKED
        FAILED -> entry.outcome == BackgroundRunOutcome.FAILED || entry.outcome == BackgroundRunOutcome.CRASHED
        ALL -> true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RunInboxScreen(
    isOnline: Boolean,
    onNavigateBack: () -> Unit,
    onOpenTimeline: (RunTimelineTarget) -> Unit,
    viewModel: RunInboxViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(RunInboxFilter.ATTENTION) }
    val runs = state.entries.filter(filter::accepts)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Run inbox") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refresh, enabled = !state.refreshing && state.serverNames.isNotEmpty()) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh VPS runs")
                    }
                },
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RunInboxFilter.entries.forEach { option ->
                    FilterChip(
                        selected = option == filter,
                        onClick = { filter = option },
                        label = { Text(option.title) },
                    )
                }
            }
            if (state.refreshing || state.loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val historyError = state.historyError
            when {
                historyError != null -> InboxMessage(historyError)
                state.failedServers.isNotEmpty() -> {
                    val names = state.failedServers.take(3).joinToString()
                    val extra = state.failedServers.size - 3
                    val targets = if (extra > 0) "$names and $extra more" else names
                    InboxMessage("Couldn’t refresh $targets. Showing saved statuses.")
                }
                !isOnline && state.entries.isNotEmpty() -> InboxMessage("Offline · showing saved statuses")
            }
            if (runs.isEmpty() && !state.loading && !state.refreshing && state.historyError == null) {
                InboxMessage(when {
                    state.serverNames.isEmpty() -> "Add a VPS connection to see its runs here."
                    state.entries.isEmpty() -> "Refresh to load past runs from your saved VPS connections."
                    else -> "No runs match this filter."
                })
            }
            LazyColumn {
                items(runs, key = RunInboxEntry::key) { entry ->
                    val target = RunTimelineTarget.create(entry.serverId, entry.runId)
                    val open = if (target == null) Modifier else Modifier.clickable { onOpenTimeline(target) }
                    ListItem(
                        modifier = open,
                        headlineContent = {
                            Text(
                                entry.title?.takeIf { it.isNotBlank() } ?: entry.runId,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        supportingContent = {
                            Column {
                                val server = state.serverNames[entry.serverId] ?: "Removed VPS"
                                Text(
                                    listOfNotNull(server, entry.branch).joinToString(" · "),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${entry.outcome.inboxLabel()} · ${formatRelativeTime(entry.updatedAtMillis)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (entry.needsAttention) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        trailingContent = if (target == null) null else {
                            { Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null) }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun InboxMessage(text: String) = Text(
    text,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

private fun BackgroundRunOutcome.inboxLabel(): String = when (this) {
    BackgroundRunOutcome.RUNNING -> "Running"
    BackgroundRunOutcome.BLOCKED -> "Blocked"
    BackgroundRunOutcome.SUCCEEDED -> "Completed"
    BackgroundRunOutcome.FAILED -> "Failed"
    BackgroundRunOutcome.CRASHED -> "Crashed"
    BackgroundRunOutcome.STOPPED -> "Stopped"
    BackgroundRunOutcome.ENDED -> "Ended · result unavailable"
    BackgroundRunOutcome.UNKNOWN -> "Status unavailable"
}
