package digital.vmstudio.xserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XServerIdentityRulesTest {

    @Test
    fun `role normalizes known values and falls back safely`() {
        assertEquals("HOST", XServerIdentityRules.normalizeRole("host"))
        assertEquals("WORKER", XServerIdentityRules.normalizeRole("unknown"))
        assertEquals("WORKER", XServerIdentityRules.normalizeRole(null))
    }

    @Test
    fun `new pairing token is strong enough`() {
        val token = XServerIdentityRules.newPairingToken()
        assertTrue(XServerIdentityRules.validatePairingToken(token))
        assertFalse(token.contains("-"))
    }

    @Test
    fun `pairing token rejects blank and short values`() {
        assertFalse(XServerIdentityRules.validatePairingToken(null))
        assertFalse(XServerIdentityRules.validatePairingToken(" "))
        assertFalse(XServerIdentityRules.validatePairingToken("short"))
        assertTrue(XServerIdentityRules.validatePairingToken("x".repeat(32)))
    }

    @Test
    fun `node id accepts only UUID values`() {
        assertTrue(XServerIdentityRules.validateNodeId("2d19df4f-82d5-4f10-a07d-7ecf4e7fe2d1"))
        assertFalse(XServerIdentityRules.validateNodeId("phone-one"))
        assertFalse(XServerIdentityRules.validateNodeId(null))
    }
}
