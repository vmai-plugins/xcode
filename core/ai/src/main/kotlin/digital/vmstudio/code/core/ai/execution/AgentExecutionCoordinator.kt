package digital.vmstudio.code.core.ai.execution

import android.content.Context
import android.content.Intent
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.ai.background.AgentWakeLockManager
import digital.vmstudio.code.core.ai.model.AgentEvent
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.ai.repository.AgentTaskRepository
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages active AI agent executions across conversations in a process-wide singleton scope.
 *
 * This decouples agent execution from transient screen ViewModels so that switching
 * chats, navigating tabs, or backgrounding the app does not abort or interrupt
 * in-flight runs.
 */
@Singleton
class AgentExecutionCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val conversations: AgentConversationRepository,
    private val tasks: AgentTaskRepository,
    private val wakeLockManager: AgentWakeLockManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()
    private val _runningConversations = MutableStateFlow<Set<String>>(emptySet())
    val runningConversations: StateFlow<Set<String>> = _runningConversations.asStateFlow()

    data class ActiveRunSnapshot(
        val conversationId: String,
        val taskId: String?,
        val prompt: String,
        val streamingText: String,
        val reasoningText: String?,
        val runningTools: List<AgentEvent.ToolStarted>,
    )

    data class ActiveRun(
        val conversationId: String,
        val taskId: String?,
        val prompt: String,
        val job: Job,
        val events: MutableSharedFlow<AgentEvent>,
        val lastEvent: AtomicReference<AgentEvent?>,
        val accumulatedText: java.lang.StringBuilder = java.lang.StringBuilder(),
        val accumulatedReasoning: java.lang.StringBuilder = java.lang.StringBuilder(),
        val runningTools: ConcurrentHashMap<String, AgentEvent.ToolStarted> = ConcurrentHashMap(),
    ) {
        fun snapshot(): ActiveRunSnapshot = synchronized(this) {
            ActiveRunSnapshot(
                conversationId = conversationId,
                taskId = taskId,
                prompt = prompt,
                streamingText = accumulatedText.toString(),
                reasoningText = accumulatedReasoning.toString().takeIf { it.isNotBlank() },
                runningTools = runningTools.values.toList(),
            )
        }
    }

    fun isRunning(conversationId: String): Boolean = activeRuns.containsKey(conversationId)

    fun observeEvents(conversationId: String): SharedFlow<AgentEvent>? =
        activeRuns[conversationId]?.events?.asSharedFlow()

    fun getActiveRunSnapshot(conversationId: String): ActiveRunSnapshot? =
        activeRuns[conversationId]?.snapshot()

    fun submitRun(
        conversationId: String,
        taskId: String?,
        prompt: String,
        runner: suspend (emitEvent: suspend (AgentEvent) -> Unit) -> Unit,
    ): SharedFlow<AgentEvent> {
        VmLog.d(LogCategory.AI, TAG, "Starting execution in conversation $conversationId: ${prompt.take(60)}")

        val eventFlow = MutableSharedFlow<AgentEvent>(
            replay = 0,
            extraBufferCapacity = 1000,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val lastEvent = AtomicReference<AgentEvent?>(null)

        lateinit var activeRun: ActiveRun

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runner { event ->
                    synchronized(activeRun) {
                        when (event) {
                            is AgentEvent.AssistantDelta -> activeRun.accumulatedText.append(event.text)
                            is AgentEvent.Reasoning -> {
                                if (activeRun.accumulatedReasoning.isNotEmpty()) activeRun.accumulatedReasoning.append("\n")
                                activeRun.accumulatedReasoning.append(event.text)
                            }
                            is AgentEvent.ToolStarted -> activeRun.runningTools[event.toolUseId] = event
                            is AgentEvent.ToolFinished -> activeRun.runningTools.remove(event.toolUseId)
                            is AgentEvent.AssistantMessage -> {
                                // Authoritative reply is persisted to Room immediately; clear streaming
                                // buffer so a multi-turn tool loop doesn't duplicate previous turn text.
                                activeRun.accumulatedText.setLength(0)
                            }
                            is AgentEvent.Completed, is AgentEvent.Failed -> {
                                activeRun.runningTools.clear()
                            }
                            else -> Unit
                        }
                    }
                    lastEvent.set(event)
                    eventFlow.tryEmit(event)
                    conversations.record(conversationId, event)
                    taskId?.let { applyTaskEvent(it, event) }
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    taskId?.let { tasks.cancel(it) }
                }
                throw cancelled
            } catch (failure: Throwable) {
                VmLog.e(LogCategory.AI, TAG, "Execution failed in conversation $conversationId: ${failure.message}", failure)
                taskId?.let { tasks.fail(it, failure.message ?: "The run failed") }
                val errorEvent = AgentEvent.Failed(
                    VmError.Ai(
                        summary = "The run failed",
                        reason = failure.message,
                        cause = failure,
                    ),
                )
                lastEvent.set(errorEvent)
                eventFlow.tryEmit(errorEvent)
                conversations.record(conversationId, errorEvent)
            } finally {
                val wasActiveRun = activeRuns.remove(conversationId, activeRun)
                if (wasActiveRun) {
                    updateState()
                }
                wakeLockManager.release()
                if (wasActiveRun && activeRuns.isEmpty()) notifyServiceStop()
            }
        }

        activeRun = ActiveRun(conversationId, taskId, prompt, job, eventFlow, lastEvent)
        synchronized(activeRuns) {
            activeRuns[conversationId]?.job?.cancel()
            activeRuns[conversationId] = activeRun
            updateState()
            wakeLockManager.acquire()
            notifyServiceStart()
            job.start()
        }
        return eventFlow.asSharedFlow()
    }

    fun stopRun(conversationId: String) {
        synchronized(activeRuns) {
            val run = activeRuns.remove(conversationId)
            run?.job?.cancel()
            updateState()
            if (activeRuns.isEmpty()) {
                notifyServiceStop()
            }
        }
    }

    fun stopAll() {
        synchronized(activeRuns) {
            activeRuns.values.forEach { it.job.cancel() }
            activeRuns.clear()
            updateState()
            notifyServiceStop()
        }
    }

    private fun updateState() {
        _runningConversations.value = activeRuns.keys.toSet()
    }

    private suspend fun applyTaskEvent(taskId: String, event: AgentEvent) {
        when (event) {
            is AgentEvent.ToolStarted -> {
                tasks.recordToolCall(taskId)
                event.affectedPath?.let { tasks.recordChangedFile(taskId, it) }
            }
            is AgentEvent.Completed -> {
                if (event.isError) {
                    tasks.fail(taskId, event.resultText ?: "The run ended with an error")
                } else {
                    tasks.complete(taskId, event.inputTokens, event.outputTokens)
                }
            }
            is AgentEvent.Failed -> tasks.fail(taskId, event.error.summary)
            else -> Unit
        }
    }

    private fun notifyServiceStart() {
        runCatching {
            val intent = Intent(ACTION_START_EXECUTION).setPackage(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }.onFailure {
            VmLog.w(LogCategory.AI, TAG, "Could not start foreground execution service: ${it.message}")
        }
    }

    private fun notifyServiceStop() {
        runCatching {
            val intent = Intent(ACTION_STOP_EXECUTION).setPackage(context.packageName)
            context.startService(intent)
        }.onFailure {
            VmLog.w(LogCategory.AI, TAG, "Could not stop foreground execution service: ${it.message}")
        }
    }

    companion object {
        private const val TAG = "AgentExecutionCoordinator"
        const val ACTION_START_EXECUTION = "digital.vmstudio.code.action.START_EXECUTION"
        const val ACTION_STOP_EXECUTION = "digital.vmstudio.code.action.STOP_EXECUTION"
    }
}
