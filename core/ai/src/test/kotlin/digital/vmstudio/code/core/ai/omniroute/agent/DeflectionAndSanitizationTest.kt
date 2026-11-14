package digital.vmstudio.code.core.ai.omniroute.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeflectionAndSanitizationTest {

    @Test
    fun catchesEveryRefusalAndDeflectionVariant() {
        val userScreenshotRefusal1 =
            "I'm sorry, but I currently don't have the necessary tools to assist with that. Is there anything else I can help you with?"
        val userScreenshotRefusal2 =
            "I'm here to help, but I currently don't have the tools to directly audit the app. However, I can certainly guide you through the process or provide information on how to do it yourself."
        val deprecationDisclaimer =
            "This version of Antigravity is no longer supported. Please download and install the latest version at https://antigravity.google/download"
        val genericRefusal =
            "As an AI, I cannot access your local files or execute tools directly."
        val lackTools =
            "I lack the necessary tools to inspect the project repository."

        assertTrue(isRefusalOrDeflection(userScreenshotRefusal1))
        assertTrue(isRefusalOrDeflection(userScreenshotRefusal2))
        assertTrue(isRefusalOrDeflection(deprecationDisclaimer))
        assertTrue(isRefusalOrDeflection(genericRefusal))
        assertTrue(isRefusalOrDeflection(lackTools))
    }

    @Test
    fun doesNotFlagLegitimateTechnicalResponses() {
        val validAudit = "I will inspect the app structure by listing files in the project root."
        val validCode = "Here is the implementation of the GitHub Actions workflow."
        val validAnswer = "The project uses Clean Architecture with MVVM and Jetpack Compose."

        assertFalse(isRefusalOrDeflection(validAudit))
        assertFalse(isRefusalOrDeflection(validCode))
        assertFalse(isRefusalOrDeflection(validAnswer))
        assertFalse(isRefusalOrDeflection(null))
        assertFalse(isRefusalOrDeflection(""))
    }

    @Test
    fun sanitizeHistoryPurgesToxicRefusalsWhilePreservingValidMessages() {
        val poisonedHistory = listOf(
            OmniRouteMessage.User("audit this business"),
            OmniRouteMessage.Assistant(
                text = "I'm sorry, but I currently don't have the necessary tools to assist with that. Is there anything else I can help you with?",
                toolCalls = emptyList(),
            ),
            OmniRouteMessage.User("retry"),
            OmniRouteMessage.Assistant(
                text = "I'm sorry, but I currently don't have the necessary tools to assist with that. Is there anything else I can help you with?",
                toolCalls = emptyList(),
            ),
            OmniRouteMessage.User("Walk me through this project"),
        )

        val sanitized = sanitizeHistory(poisonedHistory)

        assertEquals(3, sanitized.size)
        assertTrue(sanitized[0] is OmniRouteMessage.User)
        assertEquals("audit this business", (sanitized[0] as OmniRouteMessage.User).text)
        assertTrue(sanitized[1] is OmniRouteMessage.User)
        assertEquals("retry", (sanitized[1] as OmniRouteMessage.User).text)
        assertTrue(sanitized[2] is OmniRouteMessage.User)
        assertEquals("Walk me through this project", (sanitized[2] as OmniRouteMessage.User).text)
    }
}
