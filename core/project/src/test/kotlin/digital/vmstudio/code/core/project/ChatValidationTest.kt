package digital.vmstudio.code.core.project

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatValidationTest {
    private val row = """{"id":"a","conversationId":"c","sequence":1,"role":"USER","status":"COMPLETE","content":"","createdAtMillis":1}"""

    private fun valid(vararg rows: String) = validChatMessages("c", JsonArray(rows.map { Json.parseToJsonElement(it) }))

    @Test fun acceptsEmptyAndValidHistory() {
        assertTrue(valid())
        assertTrue(valid(row))
    }

    @Test fun rejectsMalformedOrConflictingHistory() {
        assertFalse(valid(row, row))
        assertFalse(valid(row, row.replace("\"a\"", "\"b\"")))
        assertFalse(valid(row.replace("USER", "UNKNOWN")))
        assertFalse(valid(row.replace("COMPLETE", "UNKNOWN")))
        assertFalse(valid(row.replace("sequence", "missing")))
        assertFalse(valid(row.replace("\"c\"", "\"other\"")))
    }
}
