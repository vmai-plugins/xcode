package digital.vmstudio.code.core.git

import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GitHubAuthCoordinatorTest {

    @Test
    fun `GitHubPaths parses virtual workspace and repository coordinates consistently`() {
        val parsed = GitHubPaths.parseWorkspacePath("/github/vmai-plugins/xcode/app/src")
        assertEquals("vmai-plugins/xcode", parsed?.repoFullName)
        assertEquals("app/src", parsed?.relativePath)
        assertEquals("/github/vmai-plugins/xcode", parsed?.virtualRootPath)

        val shortParsed = GitHubPaths.parseWorkspacePath("gh/octocat/hello-world/README.md", allowShortOrSlug = true)
        assertEquals("octocat/hello-world", shortParsed?.repoFullName)
        assertEquals("README.md", shortParsed?.relativePath)

        assertNull(GitHubPaths.parseWorkspacePath("/home/user/repo"))

        assertEquals(
            "vmai-plugins" to "xcode",
            GitHubPaths.extractRepoCoordinates("https://github.com/vmai-plugins/xcode.git"),
        )
        assertEquals(
            "vmai-plugins" to "xcode",
            GitHubPaths.extractRepoCoordinates("git@github.com:vmai-plugins/xcode.git"),
        )
        assertEquals(
            "octocat" to "hello-world",
            GitHubPaths.extractRepoCoordinates("octocat/hello-world"),
        )
    }

    @Test
    fun `device auth URL embeds URL-encoded user code for zero-typing verification`() {
        val auth = GitHubDeviceAuth(
            deviceCode = "dev-123",
            userCode = "WDJB-MJHT",
            verificationUri = "https://github.com/login/device",
            expiresInSeconds = 900,
            intervalSeconds = 5,
        )
        assertEquals("https://github.com/login/device?user_code=WDJB-MJHT", auth.verificationUrlWithCode)
    }

    @Test
    fun `signOut clears token and resets coordinator state`() = runBlocking {
        val prefsFlow = MutableStateFlow(
            UserPreferences(
                githubTokenCredentialId = "cred-1",
                githubUsername = "octocat",
            ),
        )
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns prefsFlow

        val client = mockk<GitHubRepositoryClient>(relaxed = true)
        coEvery { client.hasToken() } returns true
        coEvery { client.clearToken() } answers {
            prefsFlow.value = UserPreferences()
            VmResult.Success(Unit)
        }

        val coordinator = GitHubAuthCoordinator(client, prefsRepo, Dispatchers.Unconfined)
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        coordinator.signOut { done.complete(Unit) }
        kotlinx.coroutines.withTimeout(5_000) { done.await() }

        coVerify(exactly = 1) { client.clearToken() }
        assertFalse(coordinator.state.value.isConnected)
        assertNull(coordinator.state.value.username)
        assertTrue(coordinator.state.value.repositories.isEmpty())
    }
}
