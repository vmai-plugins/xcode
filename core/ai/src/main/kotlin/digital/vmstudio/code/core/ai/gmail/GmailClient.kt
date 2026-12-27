package digital.vmstudio.code.core.ai.gmail

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thin Gmail REST client. The agent tools receive the raw JSON responses, the
 * same way the Google Drive and Sheets tools do, so the model can read the
 * structure. Access tokens are resolved by GoogleWorkspaceTokenManager before
 * every call, so expired tokens are refreshed.
 */
@Singleton
class GmailClient @Inject constructor(
    private val httpClient: VmHttpClient,
) {
    suspend fun searchMessages(
        accessToken: String,
        query: String,
        maxResults: Int = 10,
    ): VmResult<String> {
        val effectiveQuery = query.trim().ifBlank { "in:inbox" }
        val limit = maxResults.coerceIn(1, MAX_SEARCH_RESULTS)
        val url = "$BASE_URL/messages?maxResults=$limit&q=${encodeUrl(effectiveQuery)}"
        return getJson(accessToken, url)
    }

    suspend fun getMessage(accessToken: String, messageId: String): VmResult<String> {
        val url = "$BASE_URL/messages/${encodeUrl(messageId)}?format=full"
        return getJson(accessToken, url)
    }

    suspend fun getThread(accessToken: String, threadId: String): VmResult<String> {
        val url = "$BASE_URL/threads/${encodeUrl(threadId)}?format=full"
        return getJson(accessToken, url)
    }

    suspend fun sendMessage(
        accessToken: String,
        to: String,
        subject: String,
        body: String,
        cc: String? = null,
        bcc: String? = null,
        threadId: String? = null,
    ): VmResult<String> {
        val raw = buildRawMessage(to, subject, body, cc, bcc)
        val payload = JSONObject()
            .put("raw", raw)
            .apply {
                threadId?.trim()?.takeIf { it.isNotBlank() }?.let { put("threadId", it) }
            }
            .toString()
        val request = Request.Builder()
            .url("$BASE_URL/messages/send")
            .header("Authorization", "Bearer ${accessToken.trim()}")
            .header("Content-Type", "application/json; charset=UTF-8")
            .post(payload.toRequestBody(MEDIA_TYPE))
            .build()
        // Never retry a send: a lost response could otherwise duplicate the email.
        return httpClient.execute(request, RetryPolicy.NONE)
    }

    private suspend fun getJson(accessToken: String, url: String): VmResult<String> {
        if (accessToken.isBlank()) {
            return VmResult.Failure(
                VmError.Authentication(
                    summary = "Gmail requires an authenticated Google account",
                    suggestedAction = "Open Connectors > Google Workspace and connect your Google account.",
                    realm = "google-gmail",
                ),
            )
        }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${accessToken.trim()}")
            .get()
            .build()
        return httpClient.execute(request)
    }

    private fun buildRawMessage(
        to: String,
        subject: String,
        body: String,
        cc: String?,
        bcc: String?,
    ): String {
        val lines = StringBuilder()
        lines.append("To: ").append(to).append("\r\n")
        if (!cc.isNullOrBlank()) lines.append("Cc: ").append(cc).append("\r\n")
        if (!bcc.isNullOrBlank()) lines.append("Bcc: ").append(bcc).append("\r\n")
        lines.append("Subject: ").append(subject).append("\r\n")
        lines.append("MIME-Version: 1.0\r\n")
        lines.append("Content-Type: text/plain; charset=UTF-8\r\n")
        lines.append("Content-Transfer-Encoding: base64\r\n\r\n")
        lines.append(Base64.getEncoder().encodeToString(body.toByteArray(Charsets.UTF_8)))
        return lines.toString()
    }

    private fun encodeUrl(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val BASE_URL = "https://gmail.googleapis.com/gmail/v1/users/me"
        const val MAX_SEARCH_RESULTS = 25
        val MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
    }
}
