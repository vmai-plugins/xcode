package digital.vmstudio.code.feature.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatMentionsTest {
    @Test fun commandsNeedAnExactToken() {
        assertEquals(setOf("webapp", "QA", "My App", "owner/site"),
            chatMentions("""a@web.org @webapp @QA, @"My App" @owner/site. @file: app.kt"""))
    }

    @Test fun ambiguousNamesRequireOwner() {
        val repos = listOf("one/site", "two/site", "one/app")
        assertNull(matchingRepository("site", repos))
        assertEquals("two/site", matchingRepository("Two/Site", repos))
        assertEquals("one/app", matchingRepository("APP", repos))
    }
}
