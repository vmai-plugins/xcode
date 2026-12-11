package digital.vmstudio.code.feature.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComposerMentionsTest {
    @Test
    fun `email does not open the mention picker`() {
        assertNull(activeComposerMention("Send it to dev@example.com"))
    }

    @Test
    fun `picker replaces the incomplete mention`() {
        assertEquals("Review @\"My project\" ", insertComposerMention("Review @my", "@\"My project\" "))
    }

    @Test
    fun `file paths with spaces survive the composer and parse once`() {
        val reference = formatComposerFileMention("docs/Release Notes.md")
        assertEquals(
            listOf("docs/Release Notes.md", "README.md"),
            composerFileMentions("Read $reference and @file:README.md before $reference"),
        )
    }
}
