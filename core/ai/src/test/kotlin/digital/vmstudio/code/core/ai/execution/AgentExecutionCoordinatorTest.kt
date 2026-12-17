package digital.vmstudio.code.core.ai.execution

import android.content.Context
import digital.vmstudio.code.core.ai.background.AgentWakeLockManager
import digital.vmstudio.code.core.ai.model.AgentEvent
import digital.vmstudio.code.core.ai.repository.AgentConversationRepository
import digital.vmstudio.code.core.ai.repository.AgentTaskRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AgentExecutionCoordinatorTest {

    @Test
    fun `a completed run is removed from active runs`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val released = CompletableDeferred<Unit>()
        every { wakeLockManager.release() } answers { released.complete(Unit) }
        val coordinator = coordinator(wakeLockManager)

        coordinator.submitRun("conversation", null, "finish") { emit ->
            emit(AgentEvent.AssistantMessage("done"))
        }

        released.await()
        assertFalse(coordinator.isRunning("conversation"))
    }

    @Test
    fun `a replaced run cannot remove its replacement`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val releaseCount = AtomicInteger()
        val firstReleased = CompletableDeferred<Unit>()
        val bothReleased = CompletableDeferred<Unit>()
        every { wakeLockManager.release() } answers {
            when (releaseCount.incrementAndGet()) {
                1 -> firstReleased.complete(Unit)
                2 -> bothReleased.complete(Unit)
            }
        }
        val coordinator = coordinator(wakeLockManager)
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val finishSecond = CompletableDeferred<Unit>()

        coordinator.submitRun("conversation", null, "first") {
            firstStarted.complete(Unit)
            awaitCancellation()
        }
        firstStarted.await()

        coordinator.submitRun("conversation", null, "second") {
            secondStarted.complete(Unit)
            finishSecond.await()
        }
        secondStarted.await()
        firstReleased.await()

        assertTrue(coordinator.isRunning("conversation"))

        finishSecond.complete(Unit)
        bothReleased.await()
        withTimeout(5_000) {
            while (coordinator.isRunning("conversation")) delay(1)
        }
        assertFalse(coordinator.isRunning("conversation"))
    }

    @Test
    fun `hundreds of uncollected events do not suspend or block execution`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val finished = CompletableDeferred<Unit>()
        every { wakeLockManager.release() } answers { finished.complete(Unit) }
        val coordinator = coordinator(wakeLockManager)

        // Submit run with 600 events and NO subscribers (simulating navigated away)
        coordinator.submitRun("conversation", null, "stream") { emit ->
            repeat(600) { i ->
                emit(AgentEvent.AssistantDelta("chunk-$i "))
            }
            emit(AgentEvent.AssistantMessage("done"))
        }

        withTimeout(5_000) {
            finished.await()
        }
        assertFalse(coordinator.isRunning("conversation"))
    }

    @Test
    fun `snapshot captures active in-flight text, reasoning, and tools`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val coordinator = coordinator(wakeLockManager)
        val readyForCheck = CompletableDeferred<Unit>()
        val finishRun = CompletableDeferred<Unit>()

        coordinator.submitRun("conv-123", "task-1", "test prompt") { emit ->
            emit(AgentEvent.Reasoning("Thinking about solution"))
            emit(AgentEvent.AssistantDelta("Hello "))
            emit(AgentEvent.AssistantDelta("world!"))
            emit(AgentEvent.ToolStarted("tool-1", "edit_file", "Editing file", "Main.kt", "{}"))
            readyForCheck.complete(Unit)
            finishRun.await()
            emit(AgentEvent.ToolFinished("tool-1", false, "done"))
            emit(AgentEvent.AssistantMessage("Hello world! Complete."))
            emit(
                AgentEvent.Completed(
                    sessionId = "sess-1",
                    resultText = "done",
                    durationMillis = 100L,
                    costUsd = 0.0,
                    inputTokens = 200L,
                    outputTokens = 50L,
                    isError = false,
                ),
            )
        }

        readyForCheck.await()
        assertTrue(coordinator.isRunning("conv-123"))

        val snapshot = coordinator.getActiveRunSnapshot("conv-123")
        org.junit.Assert.assertNotNull(snapshot)
        org.junit.Assert.assertEquals("Hello world!", snapshot?.streamingText)
        org.junit.Assert.assertEquals("Thinking about solution", snapshot?.reasoningText)
        org.junit.Assert.assertEquals(1, snapshot?.runningTools?.size)
        org.junit.Assert.assertEquals("tool-1", snapshot?.runningTools?.first()?.toolUseId)

        finishRun.complete(Unit)
        withTimeout(5_000) {
            while (coordinator.isRunning("conv-123")) delay(10)
        }
        assertFalse(coordinator.isRunning("conv-123"))
    }

    @Test
    fun `multiple concurrent chats execute independently and assistant message clears streaming buffer`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val coordinator = coordinator(wakeLockManager)
        val aTurn1Done = CompletableDeferred<Unit>()
        val finishA = CompletableDeferred<Unit>()
        val bStarted = CompletableDeferred<Unit>()
        val finishB = CompletableDeferred<Unit>()

        coordinator.submitRun("conv-A", "task-a", "prompt A") { emit ->
            emit(AgentEvent.AssistantDelta("Turn 1 draft"))
            emit(AgentEvent.AssistantMessage("Turn 1 finalized"))
            aTurn1Done.complete(Unit)
            finishA.await()
            emit(AgentEvent.AssistantDelta("Turn 2 fresh"))
        }

        coordinator.submitRun("conv-B", "task-b", "prompt B") { emit ->
            bStarted.complete(Unit)
            finishB.await()
            emit(AgentEvent.AssistantMessage("B done"))
        }

        aTurn1Done.await()
        bStarted.await()
        assertTrue(coordinator.isRunning("conv-A"))
        assertTrue(coordinator.isRunning("conv-B"))
        org.junit.Assert.assertEquals("", coordinator.getActiveRunSnapshot("conv-A")?.streamingText)

        finishB.complete(Unit)
        withTimeout(5_000) {
            while (coordinator.isRunning("conv-B")) delay(10)
        }
        assertTrue("conv-A must remain active after conv-B completes", coordinator.isRunning("conv-A"))

        finishA.complete(Unit)
        withTimeout(5_000) {
            while (coordinator.isRunning("conv-A")) delay(10)
        }
        assertFalse(coordinator.isRunning("conv-A"))
    }

    @Test
    fun `switching away and back reattaches to the same run`() = runBlocking {
        val coordinator = coordinator(mockk(relaxed = true))
        val continueFirst = CompletableDeferred<Unit>()
        val progressed = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        coordinator.submitRun("first", null, "first prompt") { emit ->
            continueFirst.await()
            emit(AgentEvent.AssistantDelta("progress while away"))
            progressed.complete(Unit)
            finishFirst.await()
        }
        try {
            withTimeout(5_000) {
                val first = checkNotNull(coordinator.attach("first"))
                val collectorReady = CompletableDeferred<Unit>()
                val observer = launch {
                    collectorReady.complete(Unit)
                    first.events.collect {}
                }
                collectorReady.await()
                observer.cancelAndJoin()

                val secondFinished = CompletableDeferred<Unit>()
                coordinator.submitRun("second", null, "second prompt") {
                    secondFinished.complete(Unit)
                }
                secondFinished.await()
                continueFirst.complete(Unit)
                progressed.await()

                val resumed = checkNotNull(coordinator.attach("first"))
                assertEquals(first.runId, resumed.runId)
                assertEquals("progress while away", resumed.snapshot.streamingText)
                finishFirst.complete(Unit)
                resumed.events.toList()
                Unit
            }
        } finally {
            finishFirst.complete(Unit)
            coordinator.stopRun("first")
        }
    }

    @Test
    fun `attach captures snapshot atomically and streams only subsequent events`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val coordinator = coordinator(wakeLockManager)
        val beforeAttachReady = CompletableDeferred<Unit>()
        val proceedAfterAttach = CompletableDeferred<Unit>()

        coordinator.enqueueOrStart("conv-attach", "q1", "attach test") { handle ->
            handle.emitEvent(AgentEvent.AssistantDelta("Before "))
            beforeAttachReady.complete(Unit)
            proceedAfterAttach.await()
            handle.emitEvent(AgentEvent.AssistantDelta("After"))
            handle.emitEvent(AgentEvent.AssistantMessage("Before After"))
        }

        beforeAttachReady.await()
        val attached = coordinator.attach("conv-attach")
        assertNotNull(attached)
        assertEquals("Before ", attached!!.snapshot.streamingText)

        val collected = mutableListOf<AgentEvent>()
        val collectJob = launch {
            attached.events.toList(collected)
        }

        proceedAfterAttach.complete(Unit)
        withTimeout(5_000) {
            collectJob.join()
        }

        assertEquals(2, collected.size)
        assertEquals(AgentEvent.AssistantDelta("After"), collected[0])
        assertEquals(AgentEvent.AssistantMessage("Before After"), collected[1])
    }

    @Test
    fun `enqueueOrStart executes queued follow-up turns sequentially without UI observer`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val coordinator = coordinator(wakeLockManager)
        val q1Started = CompletableDeferred<Unit>()
        val finishQ1 = CompletableDeferred<Unit>()
        val q2Started = CompletableDeferred<Unit>()
        val finishQ2 = CompletableDeferred<Unit>()

        val first = coordinator.enqueueOrStart("conv-queue", "q1", "first turn") {
            q1Started.complete(Unit)
            finishQ1.await()
        }
        assertTrue(first.startedImmediately)
        q1Started.await()

        val second = coordinator.enqueueOrStart("conv-queue", "q2", "second turn") {
            q2Started.complete(Unit)
            finishQ2.await()
        }
        assertFalse(second.startedImmediately)
        assertEquals(listOf("q2"), coordinator.queuedRuns.value["conv-queue"]?.map { it.id })

        finishQ1.complete(Unit)
        withTimeout(5_000) {
            q2Started.await()
        }
        assertTrue(coordinator.isRunning("conv-queue"))
        assertTrue(coordinator.queuedRuns.value["conv-queue"].isNullOrEmpty())

        finishQ2.complete(Unit)
        withTimeout(5_000) {
            while (coordinator.isRunning("conv-queue")) delay(10)
        }
        assertFalse(coordinator.isRunning("conv-queue"))
    }

    @Test
    fun `steerNow replaces active run while preserving remaining queued turns`() = runBlocking {
        val wakeLockManager = mockk<AgentWakeLockManager>(relaxed = true)
        val coordinator = coordinator(wakeLockManager)
        val q1Started = CompletableDeferred<Unit>()
        val q1Cancelled = CompletableDeferred<Unit>()
        val q2Started = CompletableDeferred<Unit>()
        val finishQ2 = CompletableDeferred<Unit>()
        val q3Started = CompletableDeferred<Unit>()
        val finishQ3 = CompletableDeferred<Unit>()

        coordinator.enqueueOrStart("conv-steer", "q1", "turn 1") {
            q1Started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                q1Cancelled.complete(Unit)
            }
        }
        q1Started.await()

        coordinator.enqueueOrStart("conv-steer", "q2", "steer target") {
            q2Started.complete(Unit)
            finishQ2.await()
        }
        coordinator.enqueueOrStart("conv-steer", "q3", "queued after steer") {
            q3Started.complete(Unit)
            finishQ3.await()
        }

        val steered = coordinator.steerNow("conv-steer", "q2")
        assertNotNull(steered)
        withTimeout(5_000) {
            q1Cancelled.await()
            q2Started.await()
        }
        assertEquals(listOf("q3"), coordinator.queuedRuns.value["conv-steer"]?.map { it.id })

        finishQ2.complete(Unit)
        withTimeout(5_000) {
            q3Started.await()
        }
        finishQ3.complete(Unit)
        withTimeout(5_000) {
            while (coordinator.isRunning("conv-steer")) delay(10)
        }
        assertFalse(coordinator.isRunning("conv-steer"))
    }

    private fun coordinator(
        wakeLockManager: AgentWakeLockManager,
    ) = AgentExecutionCoordinator(
        context = mockk<Context>(relaxed = true),
        conversations = mockk<AgentConversationRepository>(relaxed = true),
        tasks = mockk<AgentTaskRepository>(relaxed = true),
        wakeLockManager = wakeLockManager,
    )
}
