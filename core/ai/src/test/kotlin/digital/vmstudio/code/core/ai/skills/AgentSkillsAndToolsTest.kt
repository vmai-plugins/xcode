package digital.vmstudio.code.core.ai.skills

import digital.vmstudio.code.core.ai.omniroute.agent.OmniRouteTool
import digital.vmstudio.code.core.ai.omniroute.agent.toAnthropicToolJson
import digital.vmstudio.code.core.ai.omniroute.agent.toOpenAiToolJson
import digital.vmstudio.code.core.ai.policy.ActionPolicy
import digital.vmstudio.code.core.ai.policy.DefaultPolicyManager
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSkillsAndToolsTest {

    @Test
    fun `built-in skills cover computer-use, browser-qa, ci, play-store, wordpress, memory`() {
        val skills = AgentSkillRegistry.listSkills()
        val ids = skills.map { it.id }.toSet()
        assertTrue("computer-use" in ids)
        assertTrue("browser-qa" in ids)
        assertTrue("github-ci-release" in ids)
        assertTrue("play-store-release" in ids)
        assertTrue("wordpress-growth" in ids)
        assertTrue("project-memory" in ids)
        skills.forEach { skill ->
            assertNotNull(AgentSkillRegistry.getSkill(skill.id))
            assertTrue(skill.tools.isNotEmpty())
            assertTrue(skill.instructions.isNotBlank())
        }
    }

    @Test
    fun `all new Computer Use and Skill tools serialize valid OpenAI and Anthropic schemas`() {
        val newTools = listOf(
            OmniRouteTool.DEVICE_SCREEN_TREE,
            OmniRouteTool.DEVICE_SCREENSHOT,
            OmniRouteTool.DEVICE_APPS,
            OmniRouteTool.DEVICE_TAP,
            OmniRouteTool.DEVICE_SWIPE,
            OmniRouteTool.DEVICE_TYPE,
            OmniRouteTool.DEVICE_KEY,
            OmniRouteTool.DEVICE_LAUNCH_APP,
            OmniRouteTool.SKILL_LIST,
            OmniRouteTool.SKILL_READ,
            OmniRouteTool.BROWSER_QA_AUDIT,
            OmniRouteTool.MEMORY_READ,
            OmniRouteTool.MEMORY_WRITE,
        )
        newTools.forEach { tool ->
            assertEquals(tool, OmniRouteTool.fromToolName(tool.toolName))
            val openAi = tool.toOpenAiToolJson()
            val anthropic = tool.toAnthropicToolJson()
            assertTrue(openAi["function"] is JsonObject)
            assertTrue(anthropic["input_schema"] is JsonObject)
        }
    }

    @Test
    fun `mutating Computer Use actions require explicit approval in DefaultPolicyManager`() {
        val policy = DefaultPolicyManager()
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("device_tap"))
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("device_swipe"))
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("device_type"))
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("device_key"))
        assertEquals(ActionPolicy.REQUIRE_APPROVAL, policy.getPolicy("device_launch_app"))

        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("device_screen_tree"))
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("device_screenshot"))
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("skill_list"))
        assertEquals(ActionPolicy.ALWAYS_ALLOW, policy.getPolicy("browser_qa_audit"))
    }
}
