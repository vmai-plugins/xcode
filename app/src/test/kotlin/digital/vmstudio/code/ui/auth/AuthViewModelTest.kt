package digital.vmstudio.code.ui.auth

import android.content.Context
import android.net.Uri
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
import digital.vmstudio.code.core.connectors.google.GoogleDriveOAuthState
import digital.vmstudio.code.core.connectors.google.GoogleUserProfile
import digital.vmstudio.code.core.connectors.google.GoogleWorkspaceSession
import digital.vmstudio.code.core.git.GitHubAuthCoordinator
import digital.vmstudio.code.core.git.GitHubAuthState
import digital.vmstudio.code.core.project.HubCredentials
import digital.vmstudio.code.core.project.HubGoogleSession
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.model.CredentialRef
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.HubCredentialManager
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import digital.vmstudio.code.core.ui.component.openOAuthBrowser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val prefsFlow = MutableStateFlow(UserPreferences())
    private lateinit var preferencesRepository: UserPreferencesRepository
    private lateinit var googleAuthClient: GoogleAuthClient
    private lateinit var projectHubClient: VmProjectHubClient
    private lateinit var credentialStore: SecureCredentialStore
    private lateinit var hubCredentialManager: HubCredentialManager
    private lateinit var driveOAuthState: GoogleDriveOAuthState
    private lateinit var gitHubAuthCoordinator: GitHubAuthCoordinator
    private lateinit var viewModel: AuthViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        mockkStatic("digital.vmstudio.code.core.ui.component.OAuthBrowserLauncherKt")
        every { openOAuthBrowser(any(), any(), any()) } returns Unit

        preferencesRepository = mockk(relaxed = true)
        every { preferencesRepository.preferences } returns prefsFlow

        googleAuthClient = mockk(relaxed = true)
        projectHubClient = mockk(relaxed = true)
        credentialStore = mockk(relaxed = true)
        hubCredentialManager = mockk()
        coEvery { hubCredentialManager.clear() } returns VmResult.Success(Unit)
        driveOAuthState = GoogleDriveOAuthState()
        gitHubAuthCoordinator = mockk(relaxed = true)
        every { gitHubAuthCoordinator.state } returns MutableStateFlow(GitHubAuthState())

        viewModel = AuthViewModel(
            preferencesRepository = preferencesRepository,
            googleAuthClient = googleAuthClient,
            projectHubClient = projectHubClient,
            credentialStore = credentialStore,
            hubCredentialManager = hubCredentialManager,
            driveOAuthState = driveOAuthState,
            gitHubAuthCoordinator = gitHubAuthCoordinator,
        )
    }

    @After
    fun tearDown() {
        unmockkStatic("digital.vmstudio.code.core.ui.component.OAuthBrowserLauncherKt")
        Dispatchers.resetMain()
    }

    @Test
    fun `Google login uses X-Brain sign-in flow and pairs hub session on callback`() = runTest {
        val fakeUri = mockk<Uri>()
        every { fakeUri.toString() } returns "https://accounts.google.com/o/oauth2/v2/auth?state=sign_in.abc"
        every { googleAuthClient.buildAuthorizationUri() } returns fakeUri

        val context = mockk<Context>(relaxed = true)
        viewModel.signInWithGoogleBrowser(context)

        io.mockk.verify(exactly = 1) { googleAuthClient.buildAuthorizationUri() }
        io.mockk.verify(exactly = 0) { googleAuthClient.buildWorkspaceAuthorizationUri() }

        every { googleAuthClient.isDriveAuthorizationState("sign_in.abc") } returns false
        every { googleAuthClient.consumeAuthorizationCodeVerifier("sign_in.abc") } returns VmResult.Success("verifier-1")
        coEvery { projectHubClient.exchangeGoogleAuthorizationCode("auth-code-1", "verifier-1") } returns VmResult.Success(
            HubGoogleSession(
                accessToken = "hub-session-token",
                expiresAt = "2027-01-01T00:00:00Z",
                userId = 7L,
                email = "founder@vmstudio.digital",
                name = "Founder",
                avatarUrl = null,
                workspaceId = 1L,
            ),
        )
        coEvery { credentialStore.put(SecretType.OAUTH_ACCESS_TOKEN, any(), any()) } returns VmResult.Success(
            CredentialRef(
                id = "hub-cred-1",
                type = SecretType.OAUTH_ACCESS_TOKEN,
                label = "VM Project Hub session",
                createdAtMillis = 1L,
            ),
        )
        coEvery { projectHubClient.syncHubCredentialsAndVps() } returns VmResult.Success(
            HubCredentials(
                githubToken = null,
                omnirouteKey = "sk-test",
                omnirouteUrl = "https://ai.vmstudio.digital",
                defaultModel = "auto/pro-coding",
                modelsUrl = null,
                kaggleUsername = null,
                vpsHost = null,
            ),
        )

        coEvery { projectHubClient.syncUniversalProjects() } returns VmResult.Success(1)
        coEvery { projectHubClient.syncAllChatsFromServer(force = true) } returns VmResult.Success(1)
        coEvery { projectHubClient.syncAllChatsToServer() } returns VmResult.Success(Unit)

        viewModel.handleGoogleAuthCode("auth-code-1", "sign_in.abc")

        coVerify(exactly = 1) { projectHubClient.exchangeGoogleAuthorizationCode("auth-code-1", "verifier-1") }
        coVerify(exactly = 1) { preferencesRepository.setHubUserTokenCredential("hub-cred-1") }
        coVerify(exactly = 1) { preferencesRepository.setUserProfile("founder@vmstudio.digital", "Founder", null) }
        coVerify(exactly = 1) { preferencesRepository.setHasSignedIn(true) }
        io.mockk.coVerifyOrder {
            preferencesRepository.setHubUserTokenCredential("hub-cred-1")
            projectHubClient.syncHubCredentialsAndVps()
            projectHubClient.syncUniversalProjects()
            projectHubClient.syncAllChatsFromServer(force = true)
            projectHubClient.syncAllChatsToServer()
        }
        assertTrue(viewModel.uiState.value.isSignedIn)
    }

    @Test
    fun `Drive OAuth callback routes to workspace session without calling Hub login exchange`() = runTest {
        every { googleAuthClient.isDriveAuthorizationState("drive.xyz") } returns true
        coEvery { googleAuthClient.exchangeCodeForWorkspaceSession("drive-code", "drive.xyz") } returns VmResult.Success(
            GoogleWorkspaceSession(
                profile = GoogleUserProfile(email = "user@vmstudio.digital", name = "Workspace User"),
                refreshToken = "1//refresh-token",
                accessToken = "ya29.access",
            ),
        )
        coEvery { credentialStore.put(SecretType.OAUTH_REFRESH_TOKEN, any(), any()) } returns VmResult.Success(
            CredentialRef(
                id = "drive-cred-1",
                type = SecretType.OAUTH_REFRESH_TOKEN,
                label = "Google Workspace token",
                createdAtMillis = 1L,
            ),
        )

        viewModel.handleGoogleAuthCode("drive-code", "drive.xyz")

        coVerify(exactly = 0) { projectHubClient.exchangeGoogleAuthorizationCode(any(), any()) }
        coVerify(exactly = 1) { preferencesRepository.setGoogleDriveRefreshTokenCredential("drive-cred-1") }
        coVerify(exactly = 0) { preferencesRepository.setUserProfile(any(), any(), any(), any()) }
        coVerify(exactly = 0) { preferencesRepository.setHasSignedIn(true) }
        assertFalse(viewModel.uiState.value.isSignedIn)
    }

    @Test
    fun `GitHub login triggers 1-click OAuth and sets developer profile when completed`() = runTest {
        val ghState = MutableStateFlow(GitHubAuthState(isConnected = true, username = "vmstudio"))
        every { gitHubAuthCoordinator.state } returns ghState
        every { gitHubAuthCoordinator.startOneClickSignIn(any(), any()) } answers {
            val callback = secondArg<(() -> Unit)?>()
            callback?.invoke()
        }

        val context = mockk<Context>(relaxed = true)
        viewModel.signInWithGitHub(context)

        coVerify(exactly = 1) {
            preferencesRepository.setUserProfile(
                email = "vmstudio@users.noreply.github.com",
                name = "@vmstudio",
                avatarUrl = "https://github.com/vmstudio.png",
                idToken = null,
            )
        }
        coVerify(exactly = 1) { preferencesRepository.setHasSignedIn(true) }
        assertTrue(viewModel.uiState.value.isSignedIn)
    }

    @Test
    fun `manual Hub key login validates pairing before storing the key`() = runTest {
        coEvery { projectHubClient.testHubKey("pairing-key") } returns VmResult.Success(1)
        coEvery { hubCredentialManager.store("pairing-key") } returns VmResult.Success(Unit)

        viewModel.signInWithToken(" pairing-key ")

        io.mockk.coVerifyOrder {
            projectHubClient.testHubKey("pairing-key")
            hubCredentialManager.store("pairing-key")
            preferencesRepository.setHasSignedIn(true)
        }
        assertTrue(viewModel.uiState.value.isSignedIn)
    }
}
