package digital.vmstudio.code.feature.ai

import digital.vmstudio.code.core.project.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationWorkspaceTest {
    @Test
    fun `uses the most specific project on the same server`() {
        val projects = listOf(
            project("Apps", "first", "/srv/apps"),
            project("X-Codes", "first", "/srv/apps/xcodes"),
            project("Different server", "second", "/srv/apps/xcodes/mobile"),
        )

        assertEquals(
            ConversationWorkspace("X-Codes", "first", "/srv/apps/xcodes"),
            findConversationWorkspace("first", "/srv/apps/xcodes/mobile", projects),
        )
    }

    @Test
    fun `a directory with a shared prefix stays separate`() {
        assertEquals(
            ConversationWorkspace("app-test", "local", "/src/app-test"),
            findConversationWorkspace(null, "/src/app-test/", listOf(project("App", null, "/src/app"))),
        )
    }

    @Test
    fun `general chat remains unfiled`() {
        assertNull(findConversationWorkspace(null, "/workspace", emptyList()))
    }

    private fun project(name: String, server: String?, path: String) = Project(
        id = name,
        name = name,
        description = "",
        serverId = server,
        remotePath = path,
        projectTypeId = "generic",
        isFavorite = false,
        lastOpenedAtMillis = 0,
    )
}
