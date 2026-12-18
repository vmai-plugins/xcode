package digital.vmstudio.code.core.git

import org.junit.Assert.*
import org.junit.Test

class BuildReviewTest {
    @Test fun flutterMinimumExtractedWithoutReplayingLogs() {
        val advice = diagnoseBuild("password=hunter123\nError: Your project's Android Gradle Plugin version " +
            "(Android Gradle Plugin version 9.1.0) is lower than Flutter's minimum supported version " +
            "of Android Gradle Plugin version 9.1.1. Please upgrade.")
        assertTrue(advice.contains("9.1.0"))
        assertTrue(advice.contains("9.1.1"))
        assertFalse(advice.contains("hunter123"))
    }

    @Test fun logHintsAvoidUnfoundedDiagnosis() {
        assertTrue(diagnoseBuild(":app:validateSigningRelease FAILED").contains("Signing failed"))
        assertTrue(diagnoseBuild("java.lang.OutOfMemoryError").contains("memory"))
        assertTrue(diagnoseBuild("Could not resolve all files. Received status code 429").contains("rate-limited"))
        assertTrue(diagnoseBuild("exit code 1").contains("No recognized"))
    }

    @Test fun secretCheckIgnoresOtherNamesAndComments() {
        val refs = signingReferences("secrets.KEYSTORE_FILE secrets['key_alias'] secrets.API_TOKEN # secrets.KEY_PASSWORD")
        assertEquals(setOf("KEYSTORE_FILE", "KEY_ALIAS"), refs)
    }

    @Test fun profileRequiresMatchingAppAndCertificate() {
        val upload = "A1".repeat(32)
        val play = "FF".repeat(32)
        assertEquals(upload, fingerprint(upload.lowercase().chunked(2).joinToString(":")))
        assertNull(fingerprint("FF".repeat(20)))
        assertEquals("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD",
            sha256Certificate("abc".toByteArray()))
        val profile = PlayProfile("co.tripcosmos.agent", upload, play)
        assertTrue(profile.check(profile.appId, upload, false).contains("upload"))
        assertTrue(profile.check(profile.appId, play, false).contains("app-signing"))
        assertTrue(profile.check(profile.appId, upload, true).startsWith("Test build"))
        assertTrue(profile.check(profile.appId, "AB".repeat(32), false).contains("Unexpected"))
        assertTrue(profile.check("other.app", play, false).contains("mismatch"))
    }
}
