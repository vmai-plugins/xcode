package digital.vmstudio.code.core.ai.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunInboxMergeTest {
    @Test
    fun `two servers with the same run ID keep independent outcomes`() {
        val first = mergeRunInbox(emptyList(), "vps-a", listOf(run(result = "failed")), 90)
        val both = mergeRunInbox(first, "vps-b", listOf(run()), 100)

        assertEquals(setOf("vps-a/xo-abcdef12", "vps-b/xo-abcdef12"), both.map { it.key }.toSet())
        assertEquals(listOf("vps-a"), both.filter { it.needsAttention }.map { it.serverId })
    }

    @Test
    fun `a blocked run remains visible offline and clears attention after completion`() {
        val blocked = mergeRunInbox(emptyList(), "vps-a", listOf(run(state = "blocked")), 90)
        assertTrue(blocked.single().needsAttention)
        assertEquals(blocked, mergeRunInbox(blocked, "vps-a", emptyList(), 100))

        val completed = run(result = "completed", finishedAt = 105)
        val saved = mergeRunInbox(blocked, "vps-a", listOf(completed), 110)
        assertFalse(saved.single().needsAttention)
        assertEquals(105L, saved.single().updatedAtMillis)
        assertEquals(saved, mergeRunInbox(saved, "vps-a", listOf(completed), 120))
    }

    @Test
    fun `interactive and unidentified sessions do not enter the inbox`() {
        val fixtures = listOf(
            run().copy(kind = BackgroundRunKind.INTERACTIVE),
            run().copy(id = null),
        )
        assertTrue(mergeRunInbox(emptyList(), "vps-a", fixtures, 100).isEmpty())
    }

    private fun run(
        state: String = "working",
        result: String? = null,
        finishedAt: Long? = null,
    ) = BackgroundRun(
        id = "xo-abcdef12",
        sessionId = null,
        cwd = "/srv/project",
        name = "Check build",
        kind = BackgroundRunKind.BACKGROUND,
        status = "running",
        state = state,
        startedAtMillis = 85,
        pid = null,
        result = result,
        finishedAtMillis = finishedAt,
    )
}
