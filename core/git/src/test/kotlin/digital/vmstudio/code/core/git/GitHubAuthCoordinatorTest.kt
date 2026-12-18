package digital.vmstudio.code.core.git

import android.net.Uri
import digital.vmstudio.code.core.common.error.VmError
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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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
        val oauthClient = mockk<GitHubOAuthClient>(relaxed = true)
        coEvery { client.hasToken() } returns true
        coEvery { client.clearToken() } answers {
            prefsFlow.value = UserPreferences()
            VmResult.Success(Unit)
        }

        val coordinator = GitHubAuthCoordinator(client, oauthClient, prefsRepo, Dispatchers.Unconfined)
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        coordinator.signOut { done.complete(Unit) }
        kotlinx.coroutines.withTimeout(5_000) { done.await() }

        coVerify(exactly = 1) { client.clearToken() }
        assertFalse(coordinator.state.value.isConnected)
        assertNull(coordinator.state.value.username)
        assertTrue(coordinator.state.value.repositories.isEmpty())
    }

    @Test
    fun `one-click sign-in polls SlowDown to Success, saves token, and loads GitHub user and repos`() = runTest {
        val prefsFlow = MutableStateFlow(UserPreferences())
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns prefsFlow

        val deviceAuth = GitHubDeviceAuth(
            deviceCode = "dev-xyz",
            userCode = "ABCD-1234",
            verificationUri = "https://github.com/login/device",
            expiresInSeconds = 900,
            intervalSeconds = 5,
        )
        val repos = listOf(
            GitHubRepository(
                id = 1L,
                fullName = "vmai-plugins/xcode",
                description = "X-Codes Android companion",
                cloneUrl = "https://github.com/vmai-plugins/xcode.git",
                defaultBranch = "main",
                isPrivate = true,
            ),
        )

        val client = mockk<GitHubRepositoryClient>(relaxed = true)
        val oauthClient = mockk<GitHubOAuthClient>(relaxed = true)
        coEvery { oauthClient.fetchOAuthConfig() } returns VmResult.Failure(VmError.Authentication("Not configured"))
        coEvery { client.requestDeviceCode() } returns VmResult.Success(deviceAuth)
        coEvery { client.pollDeviceToken(deviceCode = "dev-xyz") } returnsMany listOf(
            VmResult.Success(GitHubDevicePollResult.Pending),
            VmResult.Success(GitHubDevicePollResult.SlowDown(5)),
            VmResult.Success(GitHubDevicePollResult.Success("gho_live_token")),
        )
        coEvery { client.saveToken("gho_live_token") } answers {
            prefsFlow.value = prefsFlow.value.copy(
                githubTokenCredentialId = "gh-cred-1",
                githubUsername = "vmstudio",
            )
            VmResult.Success(Unit)
        }
        coEvery { client.hasToken() } answers { prefsFlow.value.githubTokenCredentialId != null }
        coEvery { client.refreshUsername() } returns VmResult.Success("vmstudio")
        coEvery { client.repositories(true, any()) } returns VmResult.Success(repos)

        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val coordinator = GitHubAuthCoordinator(client, oauthClient, prefsRepo, testDispatcher, testDispatcher)
        val launchedUrls = mutableListOf<String>()
        var signedInCount = 0

        coordinator.startOneClickSignIn(
            openUrl = { launchedUrls += it },
            onSignedIn = { signedInCount++ },
        )
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("https://github.com/login/device?user_code=ABCD-1234"), launchedUrls)
        coVerify(exactly = 1) { client.saveToken("gho_live_token") }
        coVerify(exactly = 1) { client.refreshUsername() }
        coVerify(exactly = 1) { client.repositories(true, any()) }
        assertEquals(1, signedInCount)
        assertTrue(coordinator.state.value.isConnected)
        assertFalse(coordinator.state.value.isAuthenticating)
        assertEquals("vmstudio", coordinator.state.value.username)
        assertEquals(1, coordinator.state.value.repositories.size)
    }

    @Test
    fun `VS Code style OAuth authorization code with PKCE exchanges code and connects`() = runTest {
        val prefsFlow = MutableStateFlow(UserPreferences())
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns prefsFlow

        val config = GitHubOAuthConfig(
            clientId = "Ov23liTestClientId",
            supportsDeviceFlow = false,
        )
        val fakeUri = mockk<Uri>()
        every { fakeUri.toString() } returns "https://github.com/login/oauth/authorize?client_id=Ov23liTestClientId&state=github.state1"

        val oauthClient = mockk<GitHubOAuthClient>(relaxed = true)
        coEvery { oauthClient.fetchOAuthConfig() } returns VmResult.Success(config)
        every { oauthClient.buildAuthorizationUri(config) } returns fakeUri
        coEvery { oauthClient.exchangeCodeForAccessToken("gh-code-123", "github.state1") } returns VmResult.Success("gho_oauth_token")

        val client = mockk<GitHubRepositoryClient>(relaxed = true)
        coEvery { client.requestDeviceCode() } returns VmResult.Failure(VmError.Network("Device flow fallback"))
        coEvery { client.saveToken("gho_oauth_token") } answers {
            prefsFlow.value = prefsFlow.value.copy(
                githubTokenCredentialId = "gh-cred-2",
                githubUsername = "vmstudio",
            )
            VmResult.Success(Unit)
        }
        coEvery { client.hasToken() } answers { prefsFlow.value.githubTokenCredentialId != null }
        coEvery { client.refreshUsername() } returns VmResult.Success("vmstudio")
        coEvery { client.repositories(true, any()) } returns VmResult.Success(emptyList())

        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val coordinator = GitHubAuthCoordinator(client, oauthClient, prefsRepo, testDispatcher, testDispatcher)
        val launchedUrls = mutableListOf<String>()
        var signedInCount = 0

        coordinator.startOneClickSignIn(
            openUrl = { launchedUrls += it },
            onSignedIn = { signedInCount++ },
        )
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("https://github.com/login/oauth/authorize?client_id=Ov23liTestClientId&state=github.state1"), launchedUrls)
        assertTrue(coordinator.state.value.isAuthenticating)

        coordinator.handleDeepLinkCallback(
            accessToken = null,
            errorMessage = null,
            state = "github.state1",
            code = "gh-code-123",
        )
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { oauthClient.exchangeCodeForAccessToken("gh-code-123", "github.state1") }
        coVerify(exactly = 1) { client.saveToken("gho_oauth_token") }
        assertEquals(1, signedInCount)
        assertTrue(coordinator.state.value.isConnected)
        assertFalse(coordinator.state.value.isAuthenticating)
        assertEquals("vmstudio", coordinator.state.value.username)
    }
}
