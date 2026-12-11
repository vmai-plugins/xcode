package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunWorkspaceTest {
    @Test
    fun `restored branch wins over later project changes`() {
        val path = "/github/example/app/subfolder"
        val state = AgentChatUiState(
            workspaceBranch = "release/mobile",
            workingDirectory = path,
            availableProjects = listOf(project(null, path, "main")),
        )

        assertEquals("release/mobile", state.effectiveWorkspaceBranch)
    }

    @Test
    fun `matching folder on another VPS cannot pick a branch for this run`() {
        val state = AgentChatUiState(
            serverId = "vps-a",
            workingDirectory = "/srv/site",
            availableProjects = listOf(project("vps-b", "/srv/site", "main")),
        )

        assertNull(state.effectiveWorkspaceBranch)
        assertEquals("deploy", state.copy(
            availableProjects = state.availableProjects + project("vps-a", "/srv/site", "deploy"),
        ).effectiveWorkspaceBranch)
    }

    private fun project(serverId: String?, path: String, branch: String) = Project(
        id = serverId.orEmpty(),
        name = "Project",
        description = "",
        serverId = serverId,
        remotePath = path,
        projectTypeId = "generic",
        isFavorite = false,
        lastOpenedAtMillis = 0,
        branch = branch,
    )
}
