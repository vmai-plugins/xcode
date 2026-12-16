package digital.vmstudio.code.core.ai.background

import org.junit.Assert.*
import org.junit.Test

class ProjectMemoryTest {
    @Test fun isolateTargets() {
        val key = memoryId("A", "/home/site", "main")
        assertEquals(key, memoryId("A", "/home/site", "main"))
        assertNotEquals(key, memoryId("B", "/home/site", "main"))
        assertNotEquals(key, memoryId("A", "/home/site2", "main"))
        assertNotEquals(key, memoryId("A", "/home/site", "dev"))
        assertNull(memoryId(null, "", null))
        assertNull(memoryId(null, "/github/one/app", null))
        assertNotNull(memoryId(null, "/github/one/app", "release"))
    }
}
