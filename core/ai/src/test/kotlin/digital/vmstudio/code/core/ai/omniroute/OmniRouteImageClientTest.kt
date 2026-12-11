package digital.vmstudio.code.core.ai.omniroute

import digital.vmstudio.code.core.common.preferences.UserPreferences
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.security.model.Secret
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniRouteImageClientTest {
    private val http = mockk<VmHttpClient>()
    private val credentials = mockk<SecureCredentialStore>()
    private val client = OmniRouteImageClient(
        object : UserPreferencesSource {
            override val preferences = flowOf(
                UserPreferences(aiBaseUrl = "https://example.com/v1", aiApiKeyCredentialId = "gateway-key"),
            )
        },
        credentials,
        http,
    )

    @Test
    fun `requests one image and disables POST replay`() = runBlocking {
        val request = slot<Request>()
        val policy = slot<RetryPolicy>()
        coEvery { credentials.read("gateway-key") } answers { VmResult.Success(Secret.of("test-key")) }
        coEvery { http.executeDetailed(capture(request), capture(policy)) } returns
            VmResult.Success(VmHttpClient.ResponseData("""{"data":[{"b64_json":"AQID"}]}""", headersOf(), 200))

        val response = client.generate("provider/image", "A red circle") as VmResult.Success
        val body = requireNotNull(request.captured.body)
        val buffer = Buffer().apply { body.writeTo(this) }
        assertArrayEquals(byteArrayOf(1, 2, 3), (response.value as ImageGenerationResult.Ready).bytes)
        assertEquals("/v1/images/generations", request.captured.url.encodedPath)
        assertEquals("Bearer test-key", request.captured.header("Authorization"))
        assertEquals(1, policy.captured.maxAttempts)
        assertTrue(body.isOneShot())
        assertTrue(buffer.readUtf8().contains("\"n\":1"))
    }

    @Test
    fun `queued generation uses returned status path and never posts again`() = runBlocking {
        val requests = mutableListOf<Request>()
        coEvery { credentials.read("gateway-key") } answers { VmResult.Success(Secret.of("test-key")) }
        coEvery { http.executeDetailed(capture(requests), any()) } returnsMany listOf(
            VmResult.Success(VmHttpClient.ResponseData("{}", headersOf("Location", "/v1/images/jobs/example"), 202)),
            VmResult.Success(VmHttpClient.ResponseData("""{"data":[{"b64_json":"AQID"}]}""", headersOf(), 200)),
        )
        val queued = (client.generate("provider/image", "A red circle") as VmResult.Success).value as ImageGenerationResult.Pending
        val result = (client.poll(queued.job) as VmResult.Success).value as ImageGenerationResult.Ready
        assertArrayEquals(byteArrayOf(1, 2, 3), result.bytes)
        assertEquals(listOf("POST", "GET"), requests.map { it.method })
        assertEquals("/v1/images/jobs/example", requests.last().url.encodedPath)
    }

    @Test
    fun `rejects a cross-origin queued status location`() = runBlocking {
        coEvery { credentials.read("gateway-key") } answers { VmResult.Success(Secret.of("test-key")) }
        coEvery { http.executeDetailed(any(), any()) } returns VmResult.Success(
            VmHttpClient.ResponseData("{}", headersOf("Location", "https://other.example/v1/images/jobs/123"), 202),
        )
        assertTrue(client.generate("provider/image", "A red circle") is VmResult.Failure)
    }

    @Test
    fun `rejects downloads from private hosts`() = runBlocking {
        coEvery { credentials.read("gateway-key") } answers { VmResult.Success(Secret.of("test-key")) }
        coEvery { http.executeDetailed(any(), any()) } returns VmResult.Success(
            VmHttpClient.ResponseData("""{"data":[{"url":"https://127.0.0.1/image.png"}]}""", headersOf(), 200),
        )
        val result = client.generate("provider/image", "A red circle") as VmResult.Failure
        assertTrue(result.error.summary.contains("public HTTPS"))
    }
}
