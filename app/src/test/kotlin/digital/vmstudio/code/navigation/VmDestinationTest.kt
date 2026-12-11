package digital.vmstudio.code.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VmDestinationTest {
    @Test
    fun `the first drawer shortcut can initialize before its route set`() {
        val servers = VmDestination.Servers

        assertEquals("servers", servers.route)
        assertTrue(servers.route in VmDestination.DRAWER_ROUTES)
    }
}
