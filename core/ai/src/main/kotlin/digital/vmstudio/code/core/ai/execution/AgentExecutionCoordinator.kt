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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages active AI agent executions and follow-up queues across conversations
 * in a process-wide singleton scope.
 *
 * This decouples agent execution and follow-up turns from transient screen ViewModels
 * so that switching chats, navigating tabs, or backgrounding the app never aborts
 * or interrupts in-flight or queued runs.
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

    data class Progress(val id: String, val prompt: String, val phase: String)
    private val _progress = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val progress = _progress.asStateFlow()

    private fun publishProgressLocked() {
        _progress.value = activeRuns.mapValues { (_, run) ->
            Progress(run.runId, run.prompt.take(120), run.phase)
        }
    }

    /** A stale stop dialog must never stop a newer turn. */
    fun stopIfCurrent(conversationId: String, runId: String): Boolean = synchronized(activeRuns) {
        if (activeRuns[conversationId]?.runId != runId) return@synchronized false
        stopRun(conversationId)
        true
    }
    private val queuedByConversation = HashMap<String, ArrayDeque<QueuedExecution>>()

    private val _runningConversations = MutableStateFlow<Set<String>>(emptySet())
    val runningConversations: StateFlow<Set<String>> = _runningConversations.asStateFlow()

    private val _activeRunIds = MutableStateFlow<Map<String, String>>(emptyMap())
    val activeRunIds: StateFlow<Map<String, String>> = _activeRunIds.asStateFlow()

    private val _queuedRuns = MutableStateFlow<Map<String, List<QueuedPromptItem>>>(emptyMap())
    val queuedRuns: StateFlow<Map<String, List<QueuedPromptItem>>> = _queuedRuns.asStateFlow()

    data class QueuedPromptItem(
        val id: String,
        val conversationId: String,
        val prompt: String,
        val attachmentCount: Int = 0,
    )

    class ExecutionHandle internal constructor(
        private val taskIdRef: AtomicReference<String?>,
        val emitEvent: suspend (AgentEvent) -> Unit,
    ) {
        fun bindTaskId(taskId: String?) {
            taskIdRef.set(taskId)
        }
    }

    private data class QueuedExecution(
        val item: QueuedPromptItem,
        val runner: suspend (ExecutionHandle) -> Unit,
    )

    data class AttachedRun(
        val runId: String,
        val snapshot: ActiveRunSnapshot,
        val events: Flow<AgentEvent>,
    )

    data class EnqueueResult(
        val startedImmediately: Boolean,
        val attached: AttachedRun?,
    )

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
        val taskIdRef: AtomicReference<String?>,
        val prompt: String,
        val job: Job,
        val events: MutableSharedFlow<AgentEvent>,
        val lastEvent: AtomicReference<AgentEvent?>,
        val runId: String = UUID.randomUUID().toString(),
        val accumulatedText: java.lang.StringBuilder = java.lang.StringBuilder(),
        val accumulatedReasoning: java.lang.StringBuilder = java.lang.StringBuilder(),
        val runningTools: ConcurrentHashMap<String, AgentEvent.ToolStarted> = ConcurrentHashMap(),
        val subscribers: MutableSet<Channel<AgentEvent>> = mutableSetOf(),
        @Volatile var phase: String = "Starting",
        @Volatile var finished: Boolean = false,
        @Volatile var explicitlyStopped: Boolean = false,
    ) {
        val taskId: String? get() = taskIdRef.get()

        fun snapshot(): ActiveRunSnapshot = synchronized(this) {
            ActiveRunSnapshot(
                conversationId = conversationId,
                taskId = taskIdRef.get(),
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

    /**
     * Atomically captures the current in-flight snapshot and registers a dedicated
     * buffered channel before returning, guaranteeing no event emitted during screen
     * switch / restoration is ever lost.
     */
    fun attach(conversationId: String): AttachedRun? {
        val activeRun = activeRuns[conversationId] ?: return null
        return attachToRun(activeRun)
    }

    private fun attachToRun(activeRun: ActiveRun): AttachedRun? = synchronized(activeRun) {
        if (activeRun.finished) {
            null
        } else {
            val channel = Channel<AgentEvent>(
                capacity = 1024,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
            activeRun.subscribers.add(channel)
            val snapshot = activeRun.snapshot()
            val flow = channel.receiveAsFlow().onCompletion {
                synchronized(activeRun) {
                    activeRun.subscribers.remove(channel)
                }
                channel.close()
            }
            AttachedRun(
                runId = activeRun.runId,
                snapshot = snapshot,
                events = flow,
            )
        }
    }

    fun submitRun(
        conversationId: String,
        taskId: String?,
        prompt: String,
        runner: suspend (emitEvent: suspend (AgentEvent) -> Unit) -> Unit,
    ): SharedFlow<AgentEvent> {
        val run = synchronized(activeRuns) {
            launchRunLocked(conversationId, AtomicReference(taskId), prompt) { handle ->
                runner(handle.emitEvent)
            }
        }
        return run.events.asSharedFlow()
    }

    /**
     * Starts [runner] immediately inside `activeRuns` when [conversationId] is idle (returning
     * an atomically attached [AttachedRun]), or appends it to [queuedRuns] to execute automatically
     * after the active run finishes—even if the user switches chats.
     */
    fun enqueueOrStart(
        conversationId: String,
        id: String,
        prompt: String,
        attachmentCount: Int = 0,
        runner: suspend (ExecutionHandle) -> Unit,
    ): EnqueueResult = synchronized(activeRuns) {
        val active = activeRuns.containsKey(conversationId)
        val hasQueue = queuedByConversation[conversationId]?.isNotEmpty() == true
        if (!active && !hasQueue) {
            val created = launchRunLocked(conversationId, AtomicReference(null), prompt, runner)
            EnqueueResult(startedImmediately = true, attached = attachToRun(created))
        } else {
            val queue = queuedByConversation.getOrPut(conversationId) { ArrayDeque() }
            queue.addLast(QueuedExecution(QueuedPromptItem(id, conversationId, prompt, attachmentCount), runner))
            updateQueueStateLocked()
            EnqueueResult(startedImmediately = false, attached = null)
        }
    }

    fun removeQueued(conversationId: String, queuedId: String) {
        synchronized(activeRuns) {
            val queue = queuedByConversation[conversationId] ?: return
            val removed = queue.removeAll { it.item.id == queuedId }
            if (queue.isEmpty()) queuedByConversation.remove(conversationId)
            if (removed) updateQueueStateLocked()
        }
    }

    /**
     * Cancels the currently active turn for [conversationId] (while preserving any other queued turns)
     * and launches the targeted queued turn immediately in coordinator scope.
     */
    fun steerNow(conversationId: String, queuedId: String): AttachedRun? = synchronized(activeRuns) {
        val queue = queuedByConversation[conversationId] ?: return@synchronized null
        val match = queue.firstOrNull { it.item.id == queuedId } ?: return@synchronized null
        queue.remove(match)
        if (queue.isEmpty()) queuedByConversation.remove(conversationId)
        updateQueueStateLocked()
        val run = launchRunLocked(conversationId, AtomicReference(null), match.item.prompt, match.runner)
        attachToRun(run)
    }

    private fun launchRunLocked(
        conversationId: String,
        taskIdRef: AtomicReference<String?>,
        prompt: String,
        runner: suspend (ExecutionHandle) -> Unit,
    ): ActiveRun {
        val logId = java.util.UUID.randomUUID().toString().take(8)
        VmLog.i(LogCategory.AI, TAG, "Run $logId started")

        val eventFlow = MutableSharedFlow<AgentEvent>(
            replay = 0,
            extraBufferCapacity = 1000,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        val lastEvent = AtomicReference<AgentEvent?>(null)

        lateinit var activeRun: ActiveRun

        val handle = ExecutionHandle(taskIdRef) { event ->
            val persistBeforeBroadcast = event is AgentEvent.AssistantMessage ||
                event is AgentEvent.Reasoning ||
                event is AgentEvent.ToolStarted ||
                event is AgentEvent.ToolFinished
            if (persistBeforeBroadcast) {
                conversations.record(conversationId, event)
            }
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
                lastEvent.set(event)
                eventFlow.tryEmit(event)
                activeRun.subscribers.forEach { subscriber -> subscriber.trySend(event) }
            }
            val phase = activeRun.runningTools.values.firstOrNull()?.name?.replace('_', ' ') ?: when (event) {
                is AgentEvent.AssistantDelta, is AgentEvent.AssistantMessage -> "Writing response"
                is AgentEvent.Reasoning -> "Thinking"
                is AgentEvent.ToolFinished -> if (event.isError) "Checking a tool error" else "Checking results"
                is AgentEvent.Completed, is AgentEvent.Failed -> "Finishing"
                else -> activeRun.phase
            }
            if (activeRun.phase != phase) synchronized(activeRuns) {
                if (activeRuns[conversationId] === activeRun) {
                    activeRun.phase = phase
                    publishProgressLocked()
                }
            }
            if (!persistBeforeBroadcast) {
                conversations.record(conversationId, event)
            }
            taskIdRef.get()?.let { applyTaskEvent(it, event) }
        }

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                runner(handle)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    taskIdRef.get()?.let { tasks.cancel(it) }
                }
                throw cancelled
            } catch (failure: Throwable) {
                VmLog.e(LogCategory.AI, TAG, "Execution failed in conversation $conversationId: ${failure.message}", failure)
                taskIdRef.get()?.let { tasks.fail(it, failure.message ?: "The run failed") }
                val errorEvent = AgentEvent.Failed(
                    VmError.Ai(
                        summary = "The run failed",
                        reason = failure.message,
                        cause = failure,
                    ),
                )
                synchronized(activeRun) {
                    activeRun.runningTools.clear()
                    lastEvent.set(errorEvent)
                    eventFlow.tryEmit(errorEvent)
                    activeRun.subscribers.forEach { subscriber -> subscriber.trySend(errorEvent) }
                }
                conversations.record(conversationId, errorEvent)
            } finally {
                synchronized(activeRun) {
                    activeRun.finished = true
                    activeRun.subscribers.forEach { subscriber -> subscriber.close() }
                    activeRun.subscribers.clear()
                }
                var shouldStopService = false
                synchronized(activeRuns) {
                    val wasActiveRun = activeRuns.remove(conversationId, activeRun)
                    if (wasActiveRun) {
                        if (!activeRun.explicitlyStopped) {
                            val queue = queuedByConversation[conversationId]
                            val nextQueued = queue?.removeFirstOrNull()
                            if (queue != null && queue.isEmpty()) {
                                queuedByConversation.remove(conversationId)
                            }
                            if (nextQueued != null) {
                                updateQueueStateLocked()
                                launchRunLocked(
                                    conversationId = conversationId,
                                    taskIdRef = AtomicReference(null),
                                    prompt = nextQueued.item.prompt,
                                    runner = nextQueued.runner,
                                )
                            }
                        }
                        updateStateLocked()
                        shouldStopService = activeRuns.isEmpty()
                    }
                }
                wakeLockManager.release()
                if (shouldStopService) notifyServiceStop()
                val outcome = when {
                    activeRun.explicitlyStopped -> "stopped or replaced"
                    lastEvent.get() is AgentEvent.Completed -> "completed"
                    lastEvent.get() is AgentEvent.Failed -> "failed"
                    else -> "ended without a final event"
                }
                VmLog.i(LogCategory.AI, TAG, "Run $logId $outcome")
            }
        }

        activeRun = ActiveRun(conversationId, taskIdRef, prompt, job, eventFlow, lastEvent)
        activeRuns[conversationId]?.let { previous ->
            previous.explicitlyStopped = true
            previous.job.cancel()
        }
        activeRuns[conversationId] = activeRun
        updateStateLocked()
        wakeLockManager.acquire()
        notifyServiceStart()
        job.start()
        return activeRun
    }

    fun stopRun(conversationId: String, clearQueue: Boolean = true) {
        synchronized(activeRuns) {
            val run = activeRuns.remove(conversationId)
            run?.explicitlyStopped = true
            run?.job?.cancel()
            if (clearQueue) {
                queuedByConversation.remove(conversationId)
                updateQueueStateLocked()
            }
            updateStateLocked()
            if (activeRuns.isEmpty()) {
                notifyServiceStop()
            }
        }
    }

    fun stopAll() {
        synchronized(activeRuns) {
            activeRuns.values.forEach {
                it.explicitlyStopped = true
                it.job.cancel()
            }
            activeRuns.clear()
            queuedByConversation.clear()
            updateQueueStateLocked()
            updateStateLocked()
            notifyServiceStop()
        }
    }

    private fun updateStateLocked() {
        publishProgressLocked()
        _runningConversations.value = activeRuns.keys.toSet()
        _activeRunIds.value = activeRuns.mapValues { it.value.runId }
    }

    private fun updateQueueStateLocked() {
        _queuedRuns.value = queuedByConversation.mapValues { (_, queue) -> queue.map { it.item } }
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
