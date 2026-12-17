package digital.vmstudio.code.core.network.http

import digital.vmstudio.code.core.common.dispatcher.IoDispatcher
import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.net.NetworkMonitor
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.pow

/** Retry policy for a request. */
data class RetryPolicy(
    val maxAttempts: Int = 3,
    val initialBackoffMillis: Long = 500,
    val maxBackoffMillis: Long = 8_000,
) {
    companion object {
        /** Streaming requests are not retried: a partial response was already shown. */
        val NONE = RetryPolicy(maxAttempts = 1)
    }
}

/**
 * The app's HTTP layer.
 *
 * Thin on purpose. Retrofit buys little for an API whose main operation is a
 * streaming, tool-calling POST, and direct OkHttp keeps full control over SSE
 * framing, cancellation and error mapping — the three things that actually matter
 * here.
 */
@Singleton
class VmHttpClient @Inject constructor(
    private val client: OkHttpClient,
    private val networkMonitor: NetworkMonitor,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {

    data class ResponseData(
        val body: String,
        val headers: Headers,
        val statusCode: Int,
    )

    /**
     * Executes a request, retrying transient failures with exponential backoff.
     *
     * Only 5xx, 408 and 429 are retried. Retrying a 4xx would repeat a request the
     * server has already rejected on its merits, and retrying a 401 can lock an
     * account out.
     */
    suspend fun execute(
        request: Request,
        policy: RetryPolicy = RetryPolicy(),
        bypassOfflineCheck: Boolean = false,
    ): VmResult<String> = when (val result = executeDetailed(request, policy, bypassOfflineCheck)) {
        is VmResult.Success -> VmResult.Success(result.value.body)
        is VmResult.Failure -> result
    }

    /** Executes a request and preserves response metadata needed by stateful protocols. */
    suspend fun executeDetailed(
        request: Request,
        policy: RetryPolicy = RetryPolicy(),
        bypassOfflineCheck: Boolean = false,
    ): VmResult<ResponseData> = withContext(ioDispatcher) {
        if (!bypassOfflineCheck) {
            offlineCheck()?.let { return@withContext VmResult.Failure(it) }
        }

        var lastError: VmError? = null
        repeat(policy.maxAttempts) { attempt ->
            try {
                val response = runInterruptible { client.newCall(request).execute() }
                response.use {
                    val body = readBoundedBody(it, MAX_RESPONSE_BYTES)
                    if (it.isSuccessful) return@withContext VmResult.Success(
                        ResponseData(body = body, headers = it.headers, statusCode = it.code),
                    )

                    val error = mapHttpError(it, body, request)
                    if (!it.isRetryable(request)) return@withContext VmResult.Failure(error)
                    lastError = error
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                val error = mapTransportError(throwable, request)
                if (!error.retryable || !transportErrorIsSafeToRetry(throwable, request)) {
                    return@withContext VmResult.Failure(error)
                }
                lastError = error
            }

            if (attempt < policy.maxAttempts - 1) {
                delay(backoffFor(attempt, policy))
            }
        }

        VmResult.Failure(lastError ?: VmError.Network(summary = "Request failed"))
    }

    /**
     * Downloads response body directly to a local destination file.
     */
    suspend fun download(
        request: Request,
        destination: File,
        policy: RetryPolicy = RetryPolicy(maxAttempts = 2),
        bypassOfflineCheck: Boolean = false,
        maxBytes: Long = Long.MAX_VALUE,
    ): VmResult<File> = withContext(ioDispatcher) {
        if (!bypassOfflineCheck) {
            offlineCheck()?.let { return@withContext VmResult.Failure(it) }
        }

        var lastError: VmError? = null
        repeat(policy.maxAttempts) { attempt ->
            try {
                val response = runInterruptible { client.newCall(request).execute() }
                response.use { res ->
                    if (!res.isSuccessful) {
                        val body = res.body?.string().orEmpty()
                        val error = mapHttpError(res, body, request)
                        if (!res.isRetryable(request)) return@withContext VmResult.Failure(error)
                        lastError = error
                    } else {
                        destination.parentFile?.mkdirs()
                        val body = res.body ?: return@withContext VmResult.Failure(
                            VmError.Network(
                                summary = "Empty response body",
                                endpoint = request.url.redactedForDisplay(),
                            ),
                        )
                        val tempFile = File(destination.parentFile, "${destination.name}.part.${System.currentTimeMillis()}")
                        try {
                            tempFile.outputStream().use { out ->
                                if (body.contentLength() > maxBytes) throw IOException("Download exceeds size limit")
                                val input = body.byteStream()
                                val buffer = ByteArray(32 * 1024)
                                var remaining = maxBytes
                                while (true) {
                                    kotlin.coroutines.coroutineContext.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (count > remaining) throw IOException("Download exceeds size limit")
                                    out.write(buffer, 0, count)
                                    remaining -= count
                                }
                            }
                            val moved = tempFile.renameTo(destination) || runCatching {
                                tempFile.copyTo(destination, overwrite = true)
                                tempFile.delete()
                                true
                            }.getOrDefault(false)
                            if (moved) {
                                return@withContext VmResult.Success(destination)
                            } else {
                                return@withContext VmResult.Failure(
                                    VmError.FileSystem(
                                        summary = "Could not finalize downloaded file",
                                        path = destination.absolutePath,
                                    ),
                                )
                            }
                        } finally {
                            if (tempFile.exists()) tempFile.delete()
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                val error = mapTransportError(throwable, request)
                if (!error.retryable || !transportErrorIsSafeToRetry(throwable, request)) {
                    return@withContext VmResult.Failure(error)
                }
                lastError = error
            }

            if (attempt < policy.maxAttempts - 1) {
                delay(backoffFor(attempt, policy))
            }
        }

        VmResult.Failure(lastError ?: VmError.Network(summary = "Download failed"))
    }

    private fun readBoundedBody(response: Response, maxBytes: Long): String {
        val body = response.body ?: return ""
        if (body.contentLength() > maxBytes) throw IOException("Response exceeds $maxBytes bytes")
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        body.byteStream().use { stream ->
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) throw IOException("Response exceeds $maxBytes bytes")
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /**
     * Streams a Server-Sent Events response line by line.
     *
     * Not retried: by the time a stream fails, partial output has usually reached the
     * user, and silently restarting would duplicate it.
     */
    fun stream(request: Request): Flow<SseEvent> = flow {
        offlineCheck()?.let { throw VmHttpException(it) }

        val response = try {
            runInterruptible { client.newCall(request).execute() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            throw VmHttpException(mapTransportError(throwable, request))
        }
        response.use {
            if (!it.isSuccessful) {
                throw VmHttpException(mapHttpError(it, it.body?.string().orEmpty(), request))
            }

            val source = it.body?.source() ?: throw VmHttpException(
                VmError.Network(
                    summary = "Empty response",
                    reason = "The server returned no body for a streaming request.",
                    endpoint = request.url.redactedForDisplay(),
                ),
            )

            val decoder = SseDecoder()
            while (true) {
                val line = try {
                    runInterruptible { source.readUtf8Line() } ?: break
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    throw VmHttpException(mapTransportError(throwable, request))
                }
                val event = decoder.decode(line) ?: continue
                if (event.isDone) return@use
                emit(event)
            }
            decoder.finish()?.takeIf { event -> !event.isDone }?.let { event -> emit(event) }
        }
    }.flowOn(ioDispatcher)

    /**
     * Refuses before dialling when the device is offline.
     *
     * The specification requires the app never to pretend a remote operation
     * succeeded; failing fast with a specific offline error also beats a 30-second
     * DNS timeout the user has to sit through.
     */
    private suspend fun offlineCheck(): VmError? {
        val online = networkMonitor.isOnlineNow() ?: networkMonitor.isOnline.first()
        return if (online) null else VmError.Offline()
    }

    /**
     * A non-idempotent request (a POST that may have been processed before the
     * failure response) is retried on 429, and for AI gateway endpoints also on
     * transient 5xx/408 errors (such as 502/503/504), where the gateway or upstream
     * proxy explicitly failed to provide a completion.
     */
    private fun Response.isRetryable(request: Request): Boolean {
        if (code == 429) return true
        val idempotent = request.method in IDEMPOTENT_METHODS
        if (idempotent && (code >= 500 || code == 408)) return true

        // AI Chat/Messages endpoints are safe to retry on upstream gateway outages (502, 503, 504)
        val isAiCompletion = request.url.encodedPath.contains("/v1/chat") ||
            request.url.encodedPath.contains("/v1/messages") ||
            request.url.encodedPath.contains("/v1/models")
        return isAiCompletion && (code == 502 || code == 503 || code == 504 || code == 408)
    }

    /**
     * For a transport-level failure, retrying a non-idempotent request is safe
     * when the request provably never reached the server, or for AI completions
     * experiencing socket timeouts or connection drops before a response arrives.
     */
    private fun transportErrorIsSafeToRetry(throwable: Throwable, request: Request): Boolean {
        if (request.method in IDEMPOTENT_METHODS) return true
        if (throwable is UnknownHostException) return true
        val isAiCompletion = request.url.encodedPath.contains("/v1/chat") ||
            request.url.encodedPath.contains("/v1/messages") ||
            request.url.encodedPath.contains("/v1/models")
        return isAiCompletion && (throwable is ConnectException || throwable is SocketTimeoutException)
    }

    private fun backoffFor(attempt: Int, policy: RetryPolicy): Long {
        val exponential = policy.initialBackoffMillis * 2.0.pow(attempt).toLong()
        // Jitter so several failed requests do not resynchronise into a thundering
        // herd against a server that is already struggling.
        val jitter = (0..(exponential / 4).toInt().coerceAtLeast(1)).random().toLong()
        return (exponential + jitter).coerceAtMost(policy.maxBackoffMillis)
    }

    private fun mapHttpError(response: Response, body: String, request: Request): VmError {
        val endpoint = request.url.redactedForDisplay()
        val excerpt = body.take(400).takeIf { it.isNotBlank() }
        val isGithub = request.url.host.contains("github.com", ignoreCase = true)
        val isAiGateway = !isGithub && (request.url.host.equals("ai.vmstudio.digital", ignoreCase = true) ||
            request.url.encodedPath.contains("/v1/chat") ||
            request.url.encodedPath.contains("/v1/messages") ||
            request.url.encodedPath.contains("/v1/models"))

        if (request.url.host == "oauth2.googleapis.com" && response.code in 400..499) {
            val code = runCatching { org.json.JSONObject(body).optString("error") }.getOrNull()
            val message = when (code) {
                "invalid_client", "unauthorized_client" -> "Google rejected the browser OAuth client. Use Android sign-in."
                "invalid_grant" -> "Google authorization expired. Start sign-in again."
                "redirect_uri_mismatch" -> "The Google callback URL does not match the OAuth configuration."
                "invalid_scope" -> "Google rejected the requested Drive or Sheets permissions."
                "access_denied" -> "Google access was denied. Check the permissions on this account."
                else -> "Google could not complete authorization (HTTP ${response.code}). Retry Android sign-in."
            }
            return VmError.Authentication(summary = message)
        }
        if (isGithub && response.code == 403) {
            return VmError.Network(
                summary = "GitHub denied this request or reached a rate limit",
                reason = excerpt,
                suggestedAction = "Check repository permissions or retry after the rate limit resets.",
                retryable = false,
                statusCode = 403,
                endpoint = endpoint,
            )
        }
        return when (response.code) {
            401, 403 -> {
                val summary = when {
                    isGithub -> "GitHub authentication required"
                    isAiGateway -> "The AI provider rejected the credentials"
                    else -> "Authentication failed (${response.code})"
                }
                val suggestion = when {
                    isGithub -> "Reconnect GitHub in Settings."
                    isAiGateway -> "Check the API key in Settings, and that it is valid for this endpoint."
                    else -> "Check credentials for this service."
                }
                VmError.Authentication(
                    summary = summary,
                    reason = excerpt ?: "Status ${response.code}.",
                    suggestedAction = suggestion,
                    realm = endpoint,
                )
            }

            404 -> {
                val isGithubOAuth = isGithub && (
                    request.url.encodedPath.contains("/login/device/code") ||
                        request.url.encodedPath.contains("/login/oauth")
                    )
                val summary = when {
                    isGithubOAuth -> "GitHub OAuth Client ID is invalid or disabled"
                    isGithub -> "GitHub resource or release not found"
                    isAiGateway -> "Endpoint not found"
                    else -> "Resource not found"
                }
                val suggestion = when {
                    isGithubOAuth -> "Check the GitHub OAuth App Client ID and Device Flow / callback settings."
                    isGithub -> "Verify that the repository and release tag exist."
                    isAiGateway -> "Check the base URL. A gateway that only implements the OpenAI API will not answer Anthropic paths, and the reverse."
                    else -> "Check the URL and endpoint path."
                }
                VmError.Network(
                    summary = summary,
                    reason = excerpt ?: "The server returned HTTP 404.",
                    suggestedAction = suggestion,
                    retryable = false,
                    statusCode = 404,
                    endpoint = endpoint,
                )
            }

            429 -> VmError.Network(
                summary = "Rate limited",
                reason = excerpt ?: "The service is throttling requests.",
                suggestedAction = "Wait a moment and try again.",
                retryable = true,
                statusCode = 429,
                endpoint = endpoint,
            )

            in 500..599 -> VmError.Network(
                summary = if (isAiGateway) "The provider is unavailable" else "Server error (${response.code})",
                reason = if (response.code == 502 && isAiGateway) {
                    "The gateway could not reach its upstream service."
                } else {
                    excerpt ?: "Status ${response.code}."
                },
                suggestedAction = if (isAiGateway) {
                    "This is a problem on the server side. Check the gateway is running and try again."
                } else {
                    "The remote server encountered an error. Try again later."
                },
                retryable = true,
                statusCode = response.code,
                endpoint = endpoint,
            )

            else -> VmError.Network(
                summary = "Request failed",
                reason = excerpt ?: "Status ${response.code}.",
                retryable = false,
                statusCode = response.code,
                endpoint = endpoint,
            )
        }
    }

    private fun mapTransportError(throwable: Throwable, request: Request): VmError {
        val endpoint = request.url.redactedForDisplay()
        return when (throwable) {
            is UnknownHostException -> VmError.Network(
                summary = "Host not found",
                reason = "${request.url.host} could not be resolved.",
                suggestedAction = "Check the base URL for typos, and your connection.",
                retryable = true,
                endpoint = endpoint,
            )

            is SocketTimeoutException -> VmError.Network(
                summary = "The provider timed out",
                reason = "No response within the request timeout.",
                suggestedAction = "The provider may be overloaded. Try again.",
                retryable = true,
                endpoint = endpoint,
            )

            // Android refuses plain http:// unless the app opts in; saying so beats a
            // generic "check your connection" that retrying can never fix.
            is UnknownServiceException -> VmError.Network(
                summary = "Plain http:// is blocked",
                reason = "Android only allows encrypted connections to ${request.url.host}.",
                suggestedAction = "Use the gateway's https:// address.",
                retryable = false,
                endpoint = endpoint,
                cause = throwable,
            )

            is SSLHandshakeException -> VmError.Network(
                summary = "Secure connection failed",
                reason = throwable.message,
                suggestedAction = "Check that the address is https:// and the server's " +
                    "certificate is valid.",
                retryable = false,
                endpoint = endpoint,
                cause = throwable,
            )

            is ConnectException -> VmError.Network(
                summary = "Could not reach the gateway",
                reason = "Nothing answered at ${request.url.host}:${request.url.port}.",
                suggestedAction = "Check the address and port, and that the gateway is running.",
                retryable = true,
                endpoint = endpoint,
                cause = throwable,
            )

            is IOException -> VmError.Network(
                summary = "Connection failed",
                reason = throwable.message,
                suggestedAction = "Check your connection and try again.",
                retryable = true,
                endpoint = endpoint,
                cause = throwable,
            )

            else -> VmError.Unexpected(reason = throwable.message, cause = throwable)
        }
    }
}

private const val MAX_RESPONSE_BYTES = 10L * 1024 * 1024
private val IDEMPOTENT_METHODS = setOf("GET", "HEAD", "OPTIONS", "PUT", "DELETE")

/** Carries a structured error out of a streaming flow, where returns are unavailable. */
class VmHttpException(val error: VmError) : IOException(error.summary)

/**
 * Endpoint string for display and logs, without query parameters.
 *
 * Some gateways accept an API key as a query parameter; including the query in an
 * error message would write that key into the diagnostics buffer.
 */
private fun okhttp3.HttpUrl.redactedForDisplay(): String =
    "$scheme://$host${if (port != -1 && port != 443 && port != 80) ":$port" else ""}$encodedPath"
