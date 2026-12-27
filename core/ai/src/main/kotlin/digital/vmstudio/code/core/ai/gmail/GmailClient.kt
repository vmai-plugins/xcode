package digital.vmstudio.code.core.ai.gmail

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

data class GmailMessageSummary(
    val id: String,
    val threadId: String,
    val subject: String,
    val from: String,
    val to: String,
    val date: String,
    val snippet: String,
)

data class GmailMessageDetail(
    val id: String,
    val threadId: String,
    val labelIds: List<String>,
    val subject: String,
    val from: String,
    val to: String,
    val cc: String,
    val date: String,
    val snippet: String,
    val bodyText: String,
)

data class GmailSendReceipt(
    val id: String,
    val threadId: String,
)

/**
 * Direct Gmail REST client used by agent tools. Access tokens are resolved by
 * GoogleWorkspaceTokenManager before every call, so expired tokens are refreshed.
 */
@Suppress("TooManyFunctions")
@Singleton
class GmailClient @Inject constructor(
    private val httpClient: VmHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun searchMessages(
        accessToken: String,
        query: String,
        maxResults: Int = 10,
    ): VmResult<List<GmailMessageSummary>> {
        val limit = maxResults.coerceIn(1, MAX_SEARCH_RESULTS)
        val effectiveQuery = query.trim().ifBlank { "in:inbox" }
        val encoded = URLEncoder.encode(effectiveQuery, "UTF-8")
        val url = "$BASE_URL/messages?maxResults=$limit&q=$encoded"
        val body = when (val res = get(accessToken, url)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> return res
        }
        val root = parseObject(body)
            ?: return VmResult.Failure(invalidResponse("Gmail search returned unreadable JSON"))
        val ids = (root["messages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.string("id")?.takeIf { id -> id.isNotBlank() } }
            .orEmpty()
        if (ids.isEmpty()) return VmResult.Success(emptyList())
        val out = mutableListOf<GmailMessageSummary>()
        var firstFailure: VmError? = null
        for (id in ids) {
            when (val summary = getMessageSummary(accessToken, id)) {
                is VmResult.Success -> out += summary.value
                is VmResult.Failure -> if (firstFailure == null) firstFailure = summary.error
            }
        }
        if (out.isEmpty() && firstFailure != null) return VmResult.Failure(firstFailure)
        return VmResult.Success(out)
    }

    suspend fun getMessageSummary(accessToken: String, messageId: String): VmResult<GmailMessageSummary> {
        val id = messageId.trim()
        if (id.isBlank()) return missingArgument("message_id")
        val url = "$BASE_URL/messages/${encodePath(id)}" +
            "?format=metadata&metadataHeaders=From&metadataHeaders=To" +
            "&metadataHeaders=Subject&metadataHeaders=Date"
        val body = when (val res = get(accessToken, url)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> return res
        }
        val root = parseObject(body)
            ?: return VmResult.Failure(invalidResponse("Gmail message metadata was unreadable"))
        val headers = parseHeaders(root)
        return VmResult.Success(
            GmailMessageSummary(
                id = root.string("id") ?: id,
                threadId = root.string("threadId").orEmpty(),
                subject = headers["subject"].orEmpty(),
                from = headers["from"].orEmpty(),
                to = headers["to"].orEmpty(),
                date = headers["date"].orEmpty(),
                snippet = root.string("snippet").orEmpty(),
            ),
        )
    }

    suspend fun getMessage(accessToken: String, messageId: String): VmResult<GmailMessageDetail> {
        val id = messageId.trim()
        if (id.isBlank()) return missingArgument("message_id")
        val url = "$BASE_URL/messages/${encodePath(id)}?format=full"
        val body = when (val res = get(accessToken, url)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> return res
        }
        val root = parseObject(body)
            ?: return VmResult.Failure(invalidResponse("Gmail message was unreadable"))
        return VmResult.Success(parseDetail(root, id))
    }

    suspend fun getThread(accessToken: String, threadId: String): VmResult<List<GmailMessageDetail>> {
        val id = threadId.trim()
        if (id.isBlank()) return missingArgument("thread_id")
        val url = "$BASE_URL/threads/${encodePath(id)}?format=full"
        val body = when (val res = get(accessToken, url)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> return res
        }
        val root = parseObject(body)
            ?: return VmResult.Failure(invalidResponse("Gmail thread was unreadable"))
        val messages = (root["messages"] as? JsonArray)
            ?.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val messageId = obj.string("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                parseDetail(obj, messageId)
            }
            .orEmpty()
        return VmResult.Success(messages)
    }

    suspend fun sendMessage(
        accessToken: String,
        to: String,
        subject: String,
        body: String,
        cc: String? = null,
        bcc: String? = null,
        threadId: String? = null,
    ): VmResult<GmailSendReceipt> {
        val recipient = to.trim()
        if (recipient.isBlank()) return missingArgument("to")
        if (body.isBlank()) return missingArgument("body")
        if (listOfNotNull(recipient, cc, bcc, subject).any { it.contains('\r') || it.contains('\n') }) {
            return VmResult.Failure(
                VmError.Validation(
                    summary = "Email header contains a line break",
                    fieldName = "to",
                    reason = "Newlines are not allowed in recipient or subject fields.",
                ),
            )
        }
        val recipients = recipient.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (recipients.isEmpty() || recipients.any { !it.contains('@') }) {
            return VmResult.Failure(
                VmError.Validation(
                    summary = "Invalid recipient address",
                    fieldName = "to",
                    reason = "Provide one or more comma-separated email addresses containing '@'.",
                ),
            )
        }
        val raw = buildRawGmailMessage(
            to = recipient,
            subject = subject.trim(),
            body = body,
            cc = cc?.trim()?.takeIf { it.isNotEmpty() },
            bcc = bcc?.trim()?.takeIf { it.isNotEmpty() },
        )
        val payload = buildJsonObject {
            put("raw", raw)
            threadId?.trim()?.takeIf { it.isNotBlank() }?.let { put("threadId", it) }
        }.toString()
        val request = Request.Builder()
            .url("$BASE_URL/messages/send")
            .header("Authorization", "Bearer ${accessToken.trim()}")
            .header("Content-Type", "application/json; charset=UTF-8")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        // Never retry a send: a lost response could otherwise duplicate the email.
        val response = when (val res = executeFriendly(request, RetryPolicy.NONE)) {
            is VmResult.Success -> res.value
            is VmResult.Failure -> return res
        }
        val root = parseObject(response)
        return if (root == null) {
            VmResult.Failure(invalidResponse("Gmail send returned unreadable JSON"))
        } else {
            VmResult.Success(
                GmailSendReceipt(
                    id = root.string("id").orEmpty(),
                    threadId = root.string("threadId").orEmpty(),
                ),
            )
        }
    }

    private suspend fun get(accessToken: String, url: String): VmResult<String> {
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
        return executeFriendly(request, RetryPolicy())
    }

    private suspend fun executeFriendly(request: Request, policy: RetryPolicy): VmResult<String> =
        when (val res = httpClient.execute(request, policy)) {
            is VmResult.Success -> res
            is VmResult.Failure -> VmResult.Failure(res.error.gmailFriendly())
        }

    private fun parseDetail(root: JsonObject, fallbackId: String): GmailMessageDetail {
        val headers = parseHeaders(root)
        val labelIds = (root["labelIds"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .orEmpty()
        val payload = root["payload"] as? JsonObject
        val bodyText = payload?.let { extractGmailBodyText(it) }.orEmpty().take(MAX_BODY_CHARS)
        return GmailMessageDetail(
            id = root.string("id") ?: fallbackId,
            threadId = root.string("threadId").orEmpty(),
            labelIds = labelIds,
            subject = headers["subject"].orEmpty(),
            from = headers["from"].orEmpty(),
            to = headers["to"].orEmpty(),
            cc = headers["cc"].orEmpty(),
            date = headers["date"].orEmpty(),
            snippet = root.string("snippet").orEmpty(),
            bodyText = bodyText,
        )
    }

    private fun parseHeaders(root: JsonObject): Map<String, String> {
        val payload = root["payload"] as? JsonObject ?: return emptyMap()
        val headers = payload["headers"] as? JsonArray ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        for (element in headers) {
            val obj = element as? JsonObject ?: continue
            val name = obj.string("name")?.lowercase() ?: continue
            val value = obj.string("value").orEmpty()
            if (!out.containsKey(name)) out[name] = value
        }
        return out
    }

    private fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun encodePath(segment: String): String = URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private fun invalidResponse(message: String): VmError =
        VmError.Network(summary = message, retryable = false)

    private fun missingArgument(field: String): VmResult.Failure =
        VmResult.Failure(
            VmError.Validation(
                summary = "Missing required argument \"$field\".",
                fieldName = field,
            ),
        )

    private fun VmError.gmailFriendly(): VmError {
        if (this is VmError.Authentication) return this
        val status = (this as? VmError.Network)?.statusCode
        if (status == 401 || status == 403) {
            return VmError.Authentication(
                summary = "Gmail authorization failed (HTTP $status)",
                reason = "The Google token is expired or lacks Gmail permission.",
                suggestedAction = "Open Connectors > Google Workspace, reconnect and grant Gmail access.",
                realm = "google-gmail",
            )
        }
        return this
    }

    private companion object {
        const val BASE_URL = "https://gmail.googleapis.com/gmail/v1/users/me"
        const val MAX_SEARCH_RESULTS = 25
        const val MAX_BODY_CHARS = 20_000
        val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
    }
}

internal fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

/** Builds a URL-safe base64 RFC 2822 message accepted by Gmail `messages.send`. */
internal fun buildRawGmailMessage(
    to: String,
    subject: String,
    body: String,
    cc: String? = null,
    bcc: String? = null,
): String {
    fun encodeHeader(value: String): String {
        val clean = value.replace("\r", " ").replace("\n", " ").trim()
        val ascii = clean.all { it.code in 32..126 }
        return if (ascii) {
            clean
        } else {
            "=?UTF-8?B?${Base64.getEncoder().encodeToString(clean.toByteArray(Charsets.UTF_8))}?="
        }
    }
    val raw = buildString {
        append("To: ").append(encodeHeader(to)).append("\r\n")
        if (!cc.isNullOrBlank()) append("Cc: ").append(encodeHeader(cc)).append("\r\n")
        if (!bcc.isNullOrBlank()) append("Bcc: ").append(encodeHeader(bcc)).append("\r\n")
        append("Subject: ").append(encodeHeader(subject)).append("\r\n")
        append("MIME-Version: 1.0\r\n")
        append("Content-Type: text/plain; charset=UTF-8\r\n")
        append("Content-Transfer-Encoding: base64\r\n\r\n")
        append(Base64.getEncoder().encodeToString(body.toByteArray(Charsets.UTF_8)))
    }
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(raw.toByteArray(Charsets.UTF_8))
}

internal fun extractGmailBodyText(payload: JsonObject): String {
    val plain = collectGmailBodies(payload, "text/plain").joinToString("\n").trim()
    if (plain.isNotBlank()) return plain
    val html = collectGmailBodies(payload, "text/html").joinToString("\n")
    return htmlToPlainText(html)
}

private fun collectGmailBodies(part: JsonObject, mimeType: String): List<String> {
    val out = mutableListOf<String>()
    val partMime = part.string("mimeType").orEmpty()
    val body = part["body"] as? JsonObject
    val data = body?.string("data")
    if (!data.isNullOrBlank() && (partMime == mimeType || partMime.isBlank())) {
        decodeGmailBase64(data)?.let { out += it }
    }
    val parts = part["parts"] as? JsonArray
    if (parts != null) {
        for (element in parts) {
            val child = element as? JsonObject ?: continue
            out += collectGmailBodies(child, mimeType)
        }
    }
    return out
}

internal fun decodeGmailBase64(data: String): String? = runCatching {
    val normalized = data.replace("\\s".toRegex(), "")
        .replace('+', '-')
        .replace('/', '_')
    String(Base64.getUrlDecoder().decode(normalized), Charsets.UTF_8)
}.getOrNull()

internal fun htmlToPlainText(html: String): String {
    if (html.isBlank()) return ""
    return html
        .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace(Regex("[ \\t]+"), " ")
        .trim()
}
