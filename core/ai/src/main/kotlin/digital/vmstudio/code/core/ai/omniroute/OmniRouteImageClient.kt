package digital.vmstudio.code.core.ai.omniroute

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.preferences.UserPreferencesSource
import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.ai.omniroute.agent.PublicOnlyDns
import digital.vmstudio.code.core.ai.omniroute.agent.isPrivateHost
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import digital.vmstudio.code.core.network.json.VmLenientJson
import digital.vmstudio.code.core.network.json.jsonString
import digital.vmstudio.code.core.security.store.SecureCredentialStore
import java.util.Base64
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

data class PendingImageJob(val gateway: String, val credentialId: String, val statusPath: String)

sealed interface ImageGenerationResult {
    data class Ready(val bytes: ByteArray) : ImageGenerationResult
    data class Pending(val job: PendingImageJob) : ImageGenerationResult
}

class OmniRouteImageClient @Inject constructor(
    private val preferences: UserPreferencesSource,
    private val credentialStore: SecureCredentialStore,
    private val http: VmHttpClient,
) {
    private val downloads = OkHttpClient.Builder()
        .dns(PublicOnlyDns)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun listModels(): VmResult<List<String>> {
        return when (val response = request()) {
            is VmResult.Failure -> response
            is VmResult.Success -> {
                val root = parse(response.value.body)
                val models = when (root) {
                    is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray)
                    is JsonArray -> root
                    else -> null
                } ?: return failure("The gateway returned an invalid image model catalog.")
                VmResult.Success(models.mapNotNull { entry ->
                    when (entry) {
                        is JsonObject -> entry.jsonString("id")
                        is JsonPrimitive -> entry.takeIf { it.isString }?.content
                        else -> null
                    }?.takeIf(String::isNotBlank)
                }.distinct().sorted())
            }
        }
    }

    suspend fun generate(model: String, prompt: String): VmResult<ImageGenerationResult> {
        if (model.isBlank() || prompt.isBlank()) return failure("Choose a model and enter an image prompt.")
        val body = buildJsonObject {
            put("model", model)
            put("prompt", prompt.trim())
            put("n", 1)
            put("response_format", "b64_json")
        }.toString().toRequestBody("application/json".toMediaType())
        // Do not replay the POST if the gateway may have started a billable generation.
        val oneShot = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        return when (val response = request(oneShot)) {
            is VmResult.Failure -> response
            is VmResult.Success -> decodeGeneration(response.value)
        }
    }

    suspend fun poll(job: PendingImageJob): VmResult<ImageGenerationResult> = when (val result = request(job = job)) {
        is VmResult.Failure -> result
        is VmResult.Success -> decodeGeneration(result.value, job)
    }

    private data class ImageResponse(val data: VmHttpClient.ResponseData, val base: HttpUrl, val credentialId: String) {
        val body get() = data.body
    }

    private suspend fun request(body: RequestBody? = null, job: PendingImageJob? = null): VmResult<ImageResponse> {
        val settings = preferences.preferences.first()
        val base = normalizeBaseUrl(settings.aiBaseUrl).toHttpUrlOrNull()
            ?.takeIf { it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null }
            ?: return failure("Configure the OmniRoute URL in AI provider settings.")
        val credentialId = settings.aiApiKeyCredentialId
            ?: return failure("Save an OmniRoute API key in AI provider settings.")
        val endpoint = base.newBuilder().addPathSegments("v1/images/generations").build()
        val url = if (job == null) endpoint else {
            if (job.gateway != base.toString() || job.credentialId != credentialId) {
                return failure("Restore the original gateway and key to check this image job.")
            }
            imageStatusUrl(base, endpoint, job.statusPath)
                ?: return failure("Invalid image job status URL.")
        }
        val key = when (val result = credentialStore.read(credentialId)) {
            is VmResult.Success -> result.value.registerForRedaction()
            is VmResult.Failure -> return result
        }
        return try {
            val request = Request.Builder().url(url)
                .applyOmniRouteAuth(key, OmniRouteDialect.OPENAI_CHAT)
                .apply { if (body != null) post(body) }
                .build()
            when (val result = http.executeDetailed(request, RetryPolicy(maxAttempts = 1))) {
                is VmResult.Failure -> result
                is VmResult.Success -> VmResult.Success(ImageResponse(result.value, base, credentialId))
            }
        } finally {
            key.wipe()
        }
    }

    private suspend fun decodeGeneration(response: ImageResponse, pending: PendingImageJob? = null): VmResult<ImageGenerationResult> {
        if (response.data.statusCode == 202) {
            val endpoint = response.base.newBuilder().addPathSegments("v1/images/generations").build()
            val location = response.data.headers["Location"]
            if (location == null && pending != null) return VmResult.Success(ImageGenerationResult.Pending(pending))
            val status = location?.let { imageStatusUrl(response.base, endpoint, it) }
                ?: return failure("The gateway accepted this request without a supported status URL.")
            return VmResult.Success(ImageGenerationResult.Pending(PendingImageJob(response.base.toString(), response.credentialId, status.encodedPath)))
        }
        val root = parse(response.body) as? JsonObject
        val image = (root?.get("data") as? JsonArray)?.firstOrNull() as? JsonObject
        val imageUrl = image?.jsonString("url")
        val encoded = image?.jsonString("b64_json")
            ?: imageUrl?.takeIf { it.startsWith("data:image/") && ";base64," in it }
                ?.substringAfter(";base64,")
        if (encoded == null) return if (imageUrl == null) failure("The gateway did not return an image.") else download(imageUrl)
        return withContext(Dispatchers.Default) { decodeInline(encoded) }
    }

    private fun decodeInline(encoded: String): VmResult<ImageGenerationResult> {
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            return failure("The gateway returned invalid image data.")
        }
        if (bytes.isEmpty()) return failure("The gateway returned an empty image.")
        return VmResult.Success(ImageGenerationResult.Ready(bytes))
    }

    private suspend fun download(rawUrl: String): VmResult<ImageGenerationResult> = withContext(Dispatchers.IO) {
        val url = rawUrl.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() && !isPrivateHost(it) }
            ?: return@withContext failure("The image URL must be a public HTTPS address.")
        try {
            runInterruptible {
                downloads.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) {
                        return@runInterruptible failure("Image download returned HTTP ${response.code}.")
                    }
                    val source = body.source()
                    if (body.contentLength() > MAX_DOWNLOAD_BYTES || source.request(MAX_DOWNLOAD_BYTES + 1)) {
                        return@runInterruptible failure("The generated image exceeded the 10 MB download limit.")
                    }
                    val bytes = source.readByteArray()
                    if (bytes.isEmpty()) failure("The gateway returned an empty image.")
                    else VmResult.Success(ImageGenerationResult.Ready(bytes))
                }
            }
        } catch (_: IOException) {
            failure("Could not download the generated image.")
        }
    }

    private fun parse(body: String) = runCatching { VmLenientJson.parseToJsonElement(body) }.getOrNull()

    private fun failure(summary: String) = VmResult.Failure(
        VmError.Ai(summary = summary, provider = "omniroute", retryable = false),
    )
}

private const val MAX_DOWNLOAD_BYTES = 10L * 1024 * 1024

internal fun imageStatusUrl(base: HttpUrl, endpoint: HttpUrl, location: String): HttpUrl? =
    endpoint.resolve(location)?.takeIf {
        it.scheme == base.scheme && it.host == base.host && it.port == base.port &&
            it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null &&
            it.encodedPath.startsWith(endpoint.encodedPath.substringBeforeLast('/') + "/") &&
            it.encodedPath != endpoint.encodedPath
    }
