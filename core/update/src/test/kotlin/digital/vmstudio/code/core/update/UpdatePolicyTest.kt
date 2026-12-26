package digital.vmstudio.code.core.update

import digital.vmstudio.code.core.update.model.GitHubReleaseAsset
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {
    private val body = """{"version":"0.26.1","versionCode":218,"packageName":"digital.vmstudio.code",
        "apkUrl":"https://apps.vmstudio.digital/x-codes/app-release.apk"}"""

    private fun hub(code: Long, input: String = body) = parseHub(Json, input, "digital.vmstudio.code", code)

    @Test fun hubUsesBuildCodeIncludingSameNameRebuilds() {
        assertEquals("0.26.1", hub(217)?.versionName)
        assertEquals(218L, hub(217)?.versionCode)
        assertNull(hub(218))
        assertNull(hub(219))
    }

    @Test fun invalidMetadataIsNotUpToDate() {
        for (bad in listOf("{}", body.replace("https:", "http:"), body.replace("digital.vmstudio.code", "other"))) {
            assertTrue(runCatching { hub(217, bad) }.isFailure)
        }
    }

    @Test fun selectionUsesExactAbiAndDeviceOrder() {
        fun asset(name: String) = GitHubReleaseAsset("$name.apk", "https://example.com/$name.apk")
        val x64 = asset("app-x86_64")
        val arm = asset("app-arm64-v8a")
        val universal = asset("app-universal")
        assertNull(selectApk(listOf(x64, arm), listOf("x86")))
        assertEquals(universal, selectApk(listOf(x64, universal), listOf("x86")))
        assertEquals(arm, selectApk(listOf(x64, arm), listOf("arm64-v8a", "x86_64")))
    }
}
