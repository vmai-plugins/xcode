package digital.vmstudio.code.pc

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import digital.vmstudio.code.core.ai.execution.AgentExecutionCoordinator
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.common.dispatcher.ApplicationScope
import digital.vmstudio.code.core.common.log.SecretRedactor
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.ssh.command.CommandLimits
import digital.vmstudio.code.core.ssh.command.CommandOutputChunk
import digital.vmstudio.code.core.ssh.connection.SshConnectionManager
import digital.vmstudio.code.core.ssh.model.Server
import digital.vmstudio.code.core.ssh.repository.ServerRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal data class PcBuildRun(
    val project: PcProject,
    val status: String = "Running",
    val log: String = "",
    val running: Boolean = true,
)

@Singleton
internal class PcBuilds @Inject constructor(
    @ApplicationScope private val scope: CoroutineScope,
    private val ssh: SshConnectionManager,
) {
    private val _runs = MutableStateFlow<Map<String, PcBuildRun>>(emptyMap())
    val runs = _runs.asStateFlow()

    @Synchronized
    fun start(server: Server, project: PcProject) {
        if (server.isProduction || runs.value[server.id]?.running == true) return
        val marker = "XCODES_BUILD_" + java.util.UUID.randomUUID().toString() + "="
        val script = runCatching { pcBuildScript(project, marker) }.getOrElse {
            _runs.value += server.id to PcBuildRun(project, "Unsupported project path", running = false)
            return
        }
        _runs.value += server.id to PcBuildRun(project)
        scope.launch {
            fun finish(status: String) {
                synchronized(this@PcBuilds) {
                    _runs.value[server.id]?.let { _runs.value += server.id to it.copy(status = status, running = false) }
                }
            }
            try {
                when (val result = ssh.session(server.id)) {
                    is VmResult.Failure -> finish(result.error.summary)
                    is VmResult.Success -> {
                        var exitCode: Int? = null
                        var reportedBySsh: Int? = null
                        result.value.executeStreaming(pcPowerShell(script), CommandLimits.LONG_RUNNING).collect { chunk ->
                            when (chunk) {
                                is CommandOutputChunk.Exited -> reportedBySsh = chunk.exitCode
                                is CommandOutputChunk.Stdout -> {
                                    if (chunk.line.startsWith(marker)) {
                                        exitCode = chunk.line.removePrefix(marker).trim().toIntOrNull()
                                    } else append(server.id, chunk.line)
                                }
                                is CommandOutputChunk.Stderr -> append(server.id, chunk.line)
                            }
                        }
                        val failureCode = reportedBySsh?.takeIf { it != 0 }
                        finish(when (val code = exitCode ?: failureCode) {
                            null -> "Build ended without a result · check output"
                            0 -> "Succeeded"
                            else -> "Build failed · exit $code"
                        })
                    }
                }
            } catch (cancel: CancellationException) {
                finish("Interrupted")
                throw cancel
            } catch (_: Exception) {
                finish("Build interrupted · check the connection and build tools")
            }
        }
    }

    @Synchronized
    private fun append(id: String, line: String) {
        val run = _runs.value[id] ?: return
        val safe = SecretRedactor.redact(line.take(2000))
        _runs.value += id to run.copy(log = (run.log + safe + "\n").takeLast(6000))
    }
}

internal data class PcScan(val serverId: String, val workspace: PcWorkspace? = null, val error: String? = null)

@HiltViewModel
internal class MyPcViewModel @Inject constructor(
    repository: ServerRepository,
    private val ssh: SshConnectionManager,
    private val builds: PcBuilds,
    coordinator: AgentExecutionCoordinator,
    conversations: AgentConversationRepository,
) : ViewModel() {
    val servers = repository.servers
    val connections = ssh.states
    val pendingKeys = ssh.pendingHostKeys
    val runs = builds.runs
    val agents = combine(coordinator.progress, conversations.observeConversations()) { progress, chats ->
        chats.filter { it.id in progress && it.serverId != null }
            .map { it to progress.getValue(it.id).phase }
    }
    private val _scan = MutableStateFlow<PcScan?>(null)
    val scan = _scan.asStateFlow()
    private var probe: Job? = null

    fun refresh(server: Server) {
        probe?.cancel()
        _scan.value = PcScan(server.id)
        probe = viewModelScope.launch {
            val next = when (val session = ssh.session(server.id)) {
                is VmResult.Failure -> PcScan(server.id, error = session.error.summary)
                is VmResult.Success -> when (val result = session.value.execute(pcPowerShell(pcDiscovery), CommandLimits.QUICK)) {
                    is VmResult.Failure -> PcScan(server.id, error = result.error.summary)
                    is VmResult.Success -> {
                        val workspace = if (result.value.exitCode == 0) {
                            runCatching { readPcWorkspace(result.value.stdout) }.getOrNull()
                        } else null
                        PcScan(server.id, workspace, if (workspace == null) "Could not scan D:\\Dev on this PC." else null)
                    }
                }
            }
            _scan.value = next
        }
    }

    suspend fun watchProcesses(server: Server) {
        while (true) {
            delay(15_000)
            val previous = _scan.value ?: continue
            val workspace = previous.workspace ?: continue
            if (previous.serverId != server.id || connections.value[server.id]?.isConnected != true) continue
            val session = (ssh.session(server.id) as? VmResult.Success)?.value ?: continue
            val result = (session.execute(pcPowerShell(pcProcesses), CommandLimits.QUICK) as? VmResult.Success)?.value
            if (result?.exitCode == 0) {
                val processes = result.stdout.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
                _scan.compareAndSet(previous, previous.copy(workspace = workspace.copy(processes = processes)))
            }
        }
    }

    fun build(server: Server, project: PcProject) {
        val current = _scan.value
        if (current?.serverId != server.id || project !in current.workspace?.projects.orEmpty()) return
        builds.start(server, project)
    }
}

internal fun Server.looksLikePc(): Boolean =
    preferredShell.orEmpty().contains("powershell", true) ||
        defaultDirectory.orEmpty().startsWith("D:", true) ||
        host.substringBefore('.').equals("msi", true) ||
        name.split(' ', '-').any { it.equals("MSI", true) } ||
        host == "100.107.28.68"

internal fun Server.looksLikeMsi(): Boolean =
    host == "100.107.28.68" || host.substringBefore('.').equals("msi", true) ||
        name.split(' ', '-').any { it.equals("MSI", true) }
