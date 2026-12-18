package digital.vmstudio.code.core.project

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesRepository
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.database.dao.ConversationDao
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.store.HubCredentialManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HubChatSyncTest {
    private val http = mockk<VmHttpClient>()
    private val conversations = mockk<ConversationDao>()
    private val hub = VmProjectHubClient(
        httpClient = http,
        projectRepository = mockk(),
        serverRepository = mockk(),
        preferencesRepository = mockk<UserPreferencesRepository> {
            every { preferences } returns flowOf(UserPreferences())
        },
        conversationDao = conversations,
        messageDao = mockk(),
        credentialStore = mockk(),
        hubCredentialManager = mockk<HubCredentialManager> {
            coEvery { read() } answers { VmResult.Success(Secret.of("test-key")) }
        },
        serverSelectionResolver = mockk(),
        ioDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun `invalid chat list surfaces failure and allows an immediate retry`() = runBlocking {
        coEvery { http.execute(any(), any<RetryPolicy>()) } returnsMany listOf(
            VmResult.Success("""{"error":"invalid response"}"""),
            VmResult.Success("[]"),
        )

        val result = hub.syncAllChatsFromServer() as VmResult.Failure
        assertEquals("Project Hub returned an invalid chat list", result.error.summary)
        assertEquals(VmResult.Success(0), hub.syncAllChatsFromServer())
        coVerify(exactly = 2) { http.execute(any(), any<RetryPolicy>()) }
    }

    @Test
    fun `chat detail download failure propagates without updating the conversation`() = runBlocking {
        val unavailable = VmResult.Failure(VmError.Network("Chat detail unavailable"))
        coEvery { http.execute(any(), any<RetryPolicy>()) } returnsMany listOf(
            VmResult.Success("""[{"id":"chat-1"}]"""),
            unavailable,
        )
        coEvery { conversations.getById("chat-1") } returns null

        assertEquals(unavailable, hub.syncAllChatsFromServer(force = true))
        coVerify(exactly = 0) { conversations.upsert(any()) }
    }
}
