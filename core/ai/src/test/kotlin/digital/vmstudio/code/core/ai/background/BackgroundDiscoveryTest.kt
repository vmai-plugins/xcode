package digital.vmstudio.code.core.ai.background

import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.entity.ServerEnvironment
import digital.vmstudio.code.core.ssh.command.CommandContext
import digital.vmstudio.code.core.ssh.command.CommandGuard
import digital.vmstudio.code.core.ssh.command.CommandResult
import digital.vmstudio.code.core.ssh.command.CommandSafety
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BackgroundDiscoveryTest {
    @Test
    fun `automatic discovery lists both runners without production confirmation`() = runTest {
        val commands = mutableListOf<String>()
        val guard = mockk<CommandGuard>()
        coEvery {
            guard.run("prod", capture(commands), any(), requestedByAgent = false, bypassConfirmation = true)
        } coAnswers { VmResult.Success(CommandResult(secondArg(), 0, "[]", "", 0L)) }

        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val gateway = OmniRouteBackgroundRunner(
            commandGuard = guard,
            remoteFileSystem = mockk(),
            serverRepository = mockk(),
            omniRoute = mockk(),
            ioDispatcher = dispatcher,
        )
        val runs = BackgroundAgentRunner(guard, gateway, dispatcher)

        assertEquals(VmResult.Success(emptyList<BackgroundRun>()), runs.list("prod", "/srv/team's app"))
        assertEquals(2, commands.size)
        val context = CommandContext(environment = ServerEnvironment.PRODUCTION, bypassConfirmation = true)
        commands.forEach { command ->
            val assessment = CommandSafety.assess(command, context)
            assertFalse(assessment.summary, assessment.isBlocked)
            assertFalse(assessment.summary, assessment.requiresConfirmation)
        }
        coVerify(exactly = 2) {
            guard.run("prod", any(), any(), requestedByAgent = false, bypassConfirmation = true)
        }
    }
}
