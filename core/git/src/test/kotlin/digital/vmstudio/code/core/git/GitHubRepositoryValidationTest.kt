package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubRepositoryValidationTest {
    @Test
    fun `invalid slugs fail before credential lookup or network access`() = runTest {
        val credentials = mockk<SecureCredentialStore>()
        val client = GitHubRepositoryClient(mockk<VmHttpClient>(), mockk<UserPreferencesRepository>(), credentials)
        listOf("", "owner", "/repo", "owner/", "owner/repo/extra", "owner/../repo", "owner/repo?ref=main", "owner/repo name").forEach { slug ->
            val result = client.getFileContent(slug, "README.md")
            assertTrue("Invalid slug was accepted: $slug", result is VmResult.Failure)
        }
        coVerify(exactly = 0) { credentials.read(any()) }
    }
}
