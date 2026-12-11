package digital.vmstudio.code.core.project

import java.time.LocalDate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HubTaskDueDateTest {
    private val today = LocalDate.of(2026, 12, 11)

    @Test
    fun openTasksDueTodayOrEarlierAreIncluded() {
        assertTrue(task("2026-12-11").isDue(today))
        assertTrue(task("2026-12-10", status = "in_progress").isDue(today))
    }

    @Test
    fun completedFutureAndUndatedTasksAreExcluded() {
        assertFalse(task("2026-12-10", status = "done").isDue(today))
        assertFalse(task("2026-12-12").isDue(today))
        assertFalse(task(null).isDue(today))
        assertFalse(task("2026-02-30").isDue(today))
    }

    private fun task(dueDate: String?, status: String = "todo") = HubTaskItem(
        id = "task-1",
        projectId = "project-1",
        projectName = "Project",
        title = "Review tasks",
        detail = "",
        status = status,
        priority = "medium",
        dueDate = dueDate,
    )
}
