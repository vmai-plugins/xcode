package digital.vmstudio.code.background

import digital.vmstudio.code.navigation.VmDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunTimelineTargetTest {
    @Test
    fun `the notification opens the original server and run`() {
        val target = RunTimelineTarget.create("vps-a", "xo-abcd1234")!!
        val reopened = RunTimelineTarget.parse(target.uri)!!

        assertEquals("vps-a", reopened.serverId)
        assertEquals("xo-abcd1234", reopened.runId)
        assertEquals("runs/vps-a/xo-abcd1234", VmDestination.RunTimeline.routeFor(reopened))
    }

    @Test
    fun `identical run IDs on different servers use distinct intents`() {
        val one = RunTimelineTarget.create("vps-a", "3f8b10c3")!!
        val other = RunTimelineTarget.create("vps-b", "3f8b10c3")!!

        assertNotEquals(one.uri, other.uri)
        assertNotEquals(VmDestination.RunTimeline.routeFor(one), VmDestination.RunTimeline.routeFor(other))
    }

    @Test
    fun `foreign and malformed links cannot supply route arguments`() {
        assertNull(RunTimelineTarget.parse("vmstudio://auth/github"))
        assertNull(RunTimelineTarget.parse("xcodes://notification/run/vps-a"))
        assertNull(RunTimelineTarget.parse("xcodes://notification/run/vps-a/abc/def"))
        assertNull(RunTimelineTarget.parse("xcodes://notification/run/vps-a/%2E%2E"))
        assertNull(RunTimelineTarget.parse("xcodes://notification/run/vps-a/-option"))
        assertNull(RunTimelineTarget.parse("xcodes://notification/run/vps-a/abc?server=vps-b"))
    }
}
