package digital.vmstudio.code.background

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.background.BackgroundAgentRunner
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.SecretRedactor
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import digital.vmstudio.code.core.ui.component.VmErrorPanel
import digital.vmstudio.code.core.ui.theme.VmTheme
import digital.vmstudio.code.navigation.VmDestination
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

internal data class RunTimelineUiState(
    val serverName: String? = null,
    val output: String? = null,
    val error: VmError? = null,
    val loading: Boolean = false,
)

@HiltViewModel
internal class RunTimelineViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val servers: ServerRepository,
    private val runner: BackgroundAgentRunner,
) : ViewModel() {
    private val target = RunTimelineTarget.create(
        savedState.get<String>(VmDestination.RunTimeline.ARG_SERVER_ID).orEmpty(),
        savedState.get<String>(VmDestination.RunTimeline.ARG_RUN_ID).orEmpty(),
    )
    val runId = target?.runId
    private val mutableState = MutableStateFlow(RunTimelineUiState())
    val state = mutableState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (mutableState.value.loading) return
        val run = target
        if (run == null) {
            mutableState.update { it.copy(error = VmError.Validation("Invalid run link")) }
            return
        }
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            when (val server = servers.get(run.serverId)) {
                is VmResult.Failure -> mutableState.update { it.copy(error = server.error, loading = false) }
                is VmResult.Success -> {
                    mutableState.update { it.copy(serverName = server.value.name) }
                    when (val logs = runner.logs(run.serverId, run.runId)) {
                        is VmResult.Failure -> mutableState.update { it.copy(error = logs.error, loading = false) }
                        is VmResult.Success -> mutableState.update {
                            it.copy(output = SecretRedactor.redact(logs.value), loading = false)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RunTimelineScreen(
    onNavigateBack: () -> Unit,
    viewModel: RunTimelineViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Run timeline") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refresh, enabled = !state.loading && viewModel.runId != null) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh timeline")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.serverName?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            viewModel.runId?.let { Text(it, style = VmTheme.code.mono) }
            if (state.loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            state.error?.let { VmErrorPanel(error = it, onRetry = viewModel::refresh) }
            state.output?.let { output ->
                SelectionContainer {
                    Text(output.ifBlank { "No output yet." }, style = VmTheme.code.mono)
                }
            }
        }
    }
}
