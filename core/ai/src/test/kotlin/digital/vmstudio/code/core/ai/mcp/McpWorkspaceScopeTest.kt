package digital.vmstudio.code.core.ai.mcp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpWorkspaceScopeTest {
    private val scoped = McpServerConfig(name = "Docs", endpointUrl = "https://example.test", projectPath = "/srv/project")

    @Test
    fun `scoped connectors require a matching workspace`() {
        assertTrue(scoped.isAvailableIn("/srv/project/"))
        assertFalse(scoped.isAvailableIn("/srv/project-other"))
        assertFalse(scoped.isAvailableIn(null))
        assertFalse(scoped.isAvailableIn(""))
        assertFalse(scoped.copy(projectPath = "/").isAvailableIn(""))
    }

    @Test
    fun `only enabled global connectors are visible everywhere`() {
        assertTrue(scoped.copy(projectPath = null).isAvailableIn(null))
        assertFalse(scoped.copy(projectPath = null, isEnabled = false).isAvailableIn("/srv/project"))
    }
}
