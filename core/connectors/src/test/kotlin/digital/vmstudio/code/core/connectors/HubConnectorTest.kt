package digital.vmstudio.code.core.connectors

import android.net.Uri
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.connectors.google.GoogleAuthClient
import digital.vmstudio.code.core.project.HubCredentials
import digital.vmstudio.code.core.project.VmProjectHubClient
import digital.vmstudio.code.core.security.store.HubCredentialManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HubConnectorTest {

    @Test
    fun `HubConnector exposes Google X-Brain OAuth and reports real pairing status`() = runBlocking {
        val hubClient = mockk<VmProjectHubClient>(relaxed = true)
        val hubCredentialManager = mockk<HubCredentialManager>(relaxed = true)
        val googleAuthClient = mockk<GoogleAuthClient>(relaxed = true)
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns MutableStateFlow(UserPreferences())

        val connector = HubConnector(hubClient, hubCredentialManager, googleAuthClient, prefsRepo)

        assertEquals("Continue with Google (X-Brain)", connector.info.primaryOAuthLabel)

        coEvery { hubClient.getEffectiveHubKey() } returns null
        assertEquals(ConnectorStatus.NOT_CONFIGURED, connector.status())

        coEvery { hubClient.getEffectiveHubKey() } returns "hub-session-token"
        assertEquals(ConnectorStatus.CONFIGURED, connector.status())

        val fakeUri = mockk<Uri>()
        every { fakeUri.toString() } returns "https://accounts.google.com/o/oauth2/v2/auth?state=sign_in.1"
        every { googleAuthClient.buildAuthorizationUri() } returns fakeUri

        var launchedUrl: String? = null
        val oauthResult = connector.startOneClickOAuth { launchedUrl = it }

        assertTrue(oauthResult.success)
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth?state=sign_in.1", launchedUrl)
        verify(exactly = 1) { googleAuthClient.buildAuthorizationUri() }
        verify(exactly = 0) { googleAuthClient.buildWorkspaceAuthorizationUri() }
    }

    @Test
    fun `HubConnector configure saves key and triggers OmniRoute X-Brain sync`() = runBlocking {
        val hubClient = mockk<VmProjectHubClient>(relaxed = true)
        val hubCredentialManager = mockk<HubCredentialManager>(relaxed = true)
        val googleAuthClient = mockk<GoogleAuthClient>(relaxed = true)
        val prefsRepo = mockk<UserPreferencesRepository>(relaxed = true)
        every { prefsRepo.preferences } returns MutableStateFlow(UserPreferences())

        coEvery { hubCredentialManager.store("vmhub_123") } returns VmResult.Success(Unit)
        coEvery { hubClient.syncHubCredentialsAndVps() } returns VmResult.Success(
            HubCredentials(
                githubToken = null,
                omnirouteKey = "sk-123",
                omnirouteUrl = "https://ai.vmstudio.digital",
                defaultModel = "auto/pro-coding",
                modelsUrl = null,
                kaggleUsername = null,
                vpsHost = null,
            ),
        )

        val connector = HubConnector(hubClient, hubCredentialManager, googleAuthClient, prefsRepo)
        val res = connector.configure(mapOf("baseUrl" to "https://vmstudio.digital", "key" to "vmhub_123"))

        assertTrue(res.success)
        coVerify(exactly = 1) { hubCredentialManager.store("vmhub_123") }
        coVerify(exactly = 1) { hubClient.syncHubCredentialsAndVps() }
    }
}
