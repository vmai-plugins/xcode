package digital.vmstudio.code.core.security.google

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.model.CredentialRef
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.model.SecretType
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GoogleWorkspaceTokenManagerTest {

    private val prefsFlow = MutableStateFlow(UserPreferences())
    private val preferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
    private val credentialStore = mockk<SecureCredentialStore>(relaxed = true)
    private val httpClient = mockk<VmHttpClient>()
    private val dispatcher = UnconfinedTestDispatcher()

    private fun manager(): GoogleWorkspaceTokenManager {
        every { preferencesRepository.preferences } returns prefsFlow
        coEvery { credentialStore.put(any(), any(), any(), any()) } returns VmResult.Success(
            CredentialRef(
                id = "acc-new",
                type = SecretType.OAUTH_ACCESS_TOKEN,
                label = "Google Workspace access token",
            ),
        )
        coEvery { credentialStore.delete(any()) } returns VmResult.Success(Unit)
        return GoogleWorkspaceTokenManager(
            preferencesRepository = preferencesRepository,
            credentialStore = credentialStore,
            httpClient = httpClient,
            json = Json { ignoreUnknownKeys = true },
            ioDispatcher = dispatcher,
        )
    }

    @Test
    fun `refresh token exchanges for a fresh access token and persists it`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveRefreshTokenCredentialId = "refresh-1",
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("refresh-1") } returns VmResult.Success(Secret.of("1//refresh"))
        val requested = slot<Request>()
        coEvery { httpClient.execute(capture(requested), any(), any()) } returns VmResult.Success(
            """{"access_token":"ya29.fresh","expires_in":3600,"token_type":"Bearer"}""",
        )
        val tokenManager = manager()

        val result = tokenManager.resolveDriveAccessToken()

        assertTrue(result is VmResult.Success)
        assertEquals("ya29.fresh", (result as VmResult.Success).value)
        assertEquals(GoogleWorkspaceTokenManager.TOKEN_ENDPOINT, requested.captured.url.toString())
        coVerify(exactly = 1) {
            preferencesRepository.setGoogleDriveTokenCredential("acc-new")
        }
        coVerify(exactly = 1) {
            preferencesRepository.setGoogleDriveTokenExpiresAtMillis(match { it > System.currentTimeMillis() })
        }
        coVerify(exactly = 1) {
            credentialStore.put(
                type = SecretType.OAUTH_ACCESS_TOKEN,
                label = any(),
                secret = any(),
                expiresAtMillis = match { it > System.currentTimeMillis() },
            )
        }
    }

    @Test
    fun `cached refreshed token is reused without another network call`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveRefreshTokenCredentialId = "refresh-1",
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("refresh-1") } returns VmResult.Success(Secret.of("1//refresh"))
        coEvery { httpClient.execute(any(), any(), any()) } returns VmResult.Success(
            """{"access_token":"ya29.fresh","expires_in":3600}""",
        )
        val tokenManager = manager()

        assertEquals(
            "ya29.fresh",
            (tokenManager.resolveDriveAccessToken() as VmResult.Success).value,
        )
        assertEquals(
            "ya29.fresh",
            (tokenManager.resolveDriveAccessToken() as VmResult.Success).value,
        )

        coVerify(exactly = 1) { httpClient.execute(any(), any(), any()) }
        coVerify(exactly = 1) { credentialStore.read("refresh-1") }
    }

    @Test
    fun `non-expired stored access token avoids refresh`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveTokenCredentialId = "acc-old",
            googleDriveRefreshTokenCredentialId = "refresh-1",
            googleDriveTokenExpiresAtMillis = System.currentTimeMillis() + 3_600_000L,
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("acc-old") } returns VmResult.Success(Secret.of("ya29.cached"))
        val tokenManager = manager()

        val result = tokenManager.resolveDriveAccessToken()

        assertEquals("ya29.cached", (result as VmResult.Success).value)
        coVerify(exactly = 0) { httpClient.execute(any(), any(), any()) }
        coVerify(exactly = 0) { credentialStore.read("refresh-1") }
    }

    @Test
    fun `expired access token refreshes and replaces the old credential`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveTokenCredentialId = "acc-old",
            googleDriveRefreshTokenCredentialId = "refresh-1",
            googleDriveTokenExpiresAtMillis = System.currentTimeMillis() - 60_000L,
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("refresh-1") } returns VmResult.Success(Secret.of("1//refresh"))
        coEvery { httpClient.execute(any(), any(), any()) } returns VmResult.Success(
            """{"access_token":"ya29.renewed","expires_in":3600}""",
        )
        val tokenManager = manager()

        val result = tokenManager.resolveDriveAccessToken()

        assertEquals("ya29.renewed", (result as VmResult.Success).value)
        coVerify(exactly = 1) { preferencesRepository.setGoogleDriveTokenCredential("acc-new") }
        coVerify(exactly = 1) { credentialStore.delete("acc-old") }
    }

    @Test
    fun `refresh-only installation resolves a drive token`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveRefreshTokenCredentialId = "refresh-only",
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("refresh-only") } returns VmResult.Success(Secret.of("1//only"))
        coEvery { httpClient.execute(any(), any(), any()) } returns VmResult.Success(
            """{"access_token":"ya29.only","expires_in":3600}""",
        )
        val tokenManager = manager()

        val result = tokenManager.resolveDriveAccessToken()

        assertEquals("ya29.only", (result as VmResult.Success).value)
    }

    @Test
    fun `invalid_grant clears revoked refresh credential and reports authentication failure`() = runTest(dispatcher) {
        prefsFlow.value = UserPreferences(
            googleDriveTokenCredentialId = "acc-old",
            googleDriveRefreshTokenCredentialId = "refresh-revoked",
            googleWorkspaceAccountEmail = "user@gmail.com",
        )
        coEvery { credentialStore.read("acc-old") } returns VmResult.Success(Secret.of("ya29.old"))
        coEvery { credentialStore.read("refresh-revoked") } returns VmResult.Success(Secret.of("1//revoked"))
        coEvery { httpClient.execute(any(), any(), any()) } returns VmResult.Failure(
            VmError.Network(
                summary = "Google token refresh failed (HTTP 400)",
                reason = """{"error":"invalid_grant","error_description":"Token has been expired or revoked."}""",
                statusCode = 400,
                retryable = false,
            ),
        )
        val tokenManager = manager()

        val result = tokenManager.resolveDriveAccessToken()

        assertTrue(result is VmResult.Failure)
        assertTrue((result as VmResult.Failure).error is VmError.Authentication)
        coVerify(exactly = 1) { preferencesRepository.setGoogleDriveRefreshTokenCredential(null) }
        coVerify(exactly = 1) { preferencesRepository.setGoogleDriveTokenCredential(null) }
        coVerify(exactly = 1) { preferencesRepository.setGoogleDriveTokenExpiresAtMillis(0L) }
        coVerify(exactly = 1) { credentialStore.delete("refresh-revoked") }
    }

    @Test
    fun `gmail profile check returns normalized email and persists it`() = runTest(dispatcher) {
        coEvery { httpClient.execute(any(), any(), any()) } returns VmResult.Success(
            """{"emailAddress":"User@Gmail.com","messagesTotal":42}""",
        )
        val tokenManager = manager()

        val result = tokenManager.fetchGmailProfileEmail("ya29.valid")

        assertEquals("user@gmail.com", (result as VmResult.Success).value)
        coVerify(exactly = 1) { preferencesRepository.setGoogleWorkspaceAccountEmail("user@gmail.com") }
    }
}
