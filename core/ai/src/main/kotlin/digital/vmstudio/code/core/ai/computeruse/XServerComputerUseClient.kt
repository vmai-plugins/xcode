package digital.vmstudio.code.core.ai.computeruse

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Authenticated HTTPS client for X-Server's Computer Use & Device Automation API (port 19091).
 * Requires SHA-256 certificate fingerprint pinning for X-Server's self-signed TLS identity.
 */
@Singleton
class XServerComputerUseClient @Inject constructor() {

    companion object {
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 19091
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    suspend fun health(
        expectedNodeId: String,
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<XServerHealth> = when (val result = get(host, port, "/health", token, tlsFingerprint)) {
        is VmResult.Failure -> result
        is VmResult.Success -> parseWorkerHealth(result.value, expectedNodeId)?.let { VmResult.Success(it) }
            ?: VmResult.Failure(VmError.Validation("Invalid X-Server health or mismatched node ID"))
    }

    suspend fun info(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = get(host, port, "/info", token, tlsFingerprint)

    suspend fun runtimeStart(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = post(host, port, "/runtime/start", "{}", token, tlsFingerprint)

    suspend fun runtimeStop(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = post(host, port, "/runtime/stop", "{}", token, tlsFingerprint)

    /** One-tap X-Brain pairing: pushes this app's hub key into the worker so
     *  it registers itself in the cluster without any manual key typing there.
     *  Goes over the same pinned, token-authenticated TLS channel as every
     *  other call — [buildClient] refuses to run without a verified fingerprint. */
    suspend fun configureHub(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        hubKey: String,
        hubBaseUrl: String,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("hubKey", hubKey)
            put("hubBaseUrl", hubBaseUrl)
        }.toString()
        return post(host, port, "/hub/config", body, token, tlsFingerprint)
    }

    /** Typed view of the worker's hub configuration + last heartbeat result,
     *  used to confirm a pairing only after X-Brain actually accepted it. */
    suspend fun hubStatus(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<HubStatus> = when (val result = get(host, port, "/hub/status", token, tlsFingerprint)) {
        is VmResult.Failure -> result
        is VmResult.Success -> parseHubStatus(result.value)?.let { VmResult.Success(it) }
            ?: VmResult.Failure(VmError.Validation("Invalid X-Server hub status response"))
    }

    suspend fun screenInfo(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = get(host, port, "/screen/info", token, tlsFingerprint)

    suspend fun screenTree(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = get(host, port, "/screen/tree", token, tlsFingerprint)

    suspend fun screenshot(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = get(host, port, "/screen/screenshot", token, tlsFingerprint)

    suspend fun listApps(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
    ): VmResult<String> = get(host, port, "/apps", token, tlsFingerprint)

    suspend fun tap(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        x: Double,
        y: Double,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("x", x)
            put("y", y)
        }.toString()
        return post(host, port, "/input/tap", body, token, tlsFingerprint)
    }

    suspend fun swipe(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        startX: Double,
        startY: Double,
        endX: Double,
        endY: Double,
        durationMs: Long = 320L,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("startX", startX)
            put("startY", startY)
            put("endX", endX)
            put("endY", endY)
            put("durationMs", durationMs)
        }.toString()
        return post(host, port, "/input/swipe", body, token, tlsFingerprint)
    }

    suspend fun typeText(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        text: String,
        x: Double? = null,
        y: Double? = null,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("text", text)
            if (x != null && y != null) {
                put("x", x)
                put("y", y)
            }
        }.toString()
        return post(host, port, "/input/type", body, token, tlsFingerprint)
    }

    suspend fun pressKey(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        action: String,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("action", action)
        }.toString()
        return post(host, port, "/input/key", body, token, tlsFingerprint)
    }

    suspend fun launchApp(
        host: String = DEFAULT_HOST,
        port: Int = DEFAULT_PORT,
        token: String,
        tlsFingerprint: String? = null,
        packageName: String,
    ): VmResult<String> {
        val body = buildJsonObject {
            put("packageName", packageName)
        }.toString()
        return post(host, port, "/app/launch", body, token, tlsFingerprint)
    }

    private suspend fun get(
        host: String,
        port: Int,
        path: String,
        token: String,
        tlsFingerprint: String?,
    ): VmResult<String> = execute(
        host = host,
        port = port,
        tlsFingerprint = tlsFingerprint,
        request = { Request.Builder()
            .url(workerUrl(host, port, path))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .get()
            .build() },
    )

    private suspend fun post(
        host: String,
        port: Int,
        path: String,
        jsonBody: String,
        token: String,
        tlsFingerprint: String?,
    ): VmResult<String> = execute(
        host = host,
        port = port,
        tlsFingerprint = tlsFingerprint,
        request = { Request.Builder()
            .url(workerUrl(host, port, path))
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(jsonBody.toRequestBody(JSON_MEDIA))
            .build() },
    )

    private suspend fun execute(
        host: String,
        port: Int,
        tlsFingerprint: String?,
        request: () -> Request,
    ): VmResult<String> = withContext(Dispatchers.IO) {
        runCatching {
            val builtRequest = request()
            val client = buildClient(tlsFingerprint, host, port)
            client.newCall(builtRequest).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@runCatching VmResult.Failure(
                        VmError.Network(
                            summary = "X-Server ($host:$port) returned HTTP ${response.code}",
                            reason = body.ifBlank { response.message },
                        ),
                    )
                }
                VmResult.Success(body)
            }
        }.getOrElse { error ->
            VmResult.Failure(
                VmError.Network(
                    summary = "Failed to reach X-Server at $host:$port",
                    reason = error.message ?: error.javaClass.simpleName,
                ),
            )
        }
    }

    internal fun buildClient(expectedFingerprint: String?, host: String, port: Int): OkHttpClient {
        val endpoint = HttpUrl.Builder().scheme("https").host(host).port(port).build()
        val pin = requireNotNull(normalizeWorkerFingerprint(expectedFingerprint)) {
            "A verified X-Server SHA-256 fingerprint is required"
        }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw java.security.cert.CertificateException("Client certificates not supported")
            }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw java.security.cert.CertificateException("Empty server certificate chain")
                leaf.checkValidity()
                if (!matchesWorkerCertificate(pin, leaf.encoded)) {
                    throw java.security.cert.CertificateException("X-Server TLS fingerprint mismatch")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustManager), java.security.SecureRandom())
        }
        val builder = OkHttpClient.Builder()
        val standardVerifier = builder.build().hostnameVerifier
        return builder
            .addInterceptor { chain ->
                val url = chain.request().url
                if (!url.isHttps || url.host != endpoint.host || url.port != endpoint.port ||
                    url.username.isNotEmpty() || url.password.isNotEmpty()
                ) {
                    throw javax.net.ssl.SSLPeerUnverifiedException("Unexpected X-Server endpoint")
                }
                chain.proceed(chain.request())
            }
            .hostnameVerifier { hostname, session ->
                val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
                leaf != null && verifyWorkerIdentity(endpoint.host, hostname, pin, leaf) {
                    standardVerifier.verify(hostname, session)
                }
            }
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()
    }
}

private val workerFingerprint = Regex("[0-9a-fA-F]{64}|(?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2}")

fun normalizeWorkerFingerprint(value: String?): String? = value?.trim()
    ?.takeIf { workerFingerprint.matches(it) }?.replace(":", "")?.lowercase()

internal fun matchesWorkerCertificate(pin: ByteArray, der: ByteArray): Boolean =
    MessageDigest.isEqual(pin, MessageDigest.getInstance("SHA-256").digest(der))

internal fun verifyWorkerIdentity(
    expectedHost: String,
    hostname: String,
    pin: ByteArray,
    leaf: X509Certificate,
    standardHostnameCheck: () -> Boolean,
): Boolean {
    if (hostname != expectedHost) return false
    return try {
        leaf.checkValidity()
        when {
            !matchesWorkerCertificate(pin, leaf.encoded) -> false
            // Check extension presence, not parsed DNS names: never downgrade a SAN certificate.
            leaf.getExtensionValue("2.5.29.17") != null -> standardHostnameCheck()
            else -> leaf.subjectX500Principal.name == "CN=X-Server"
        }
    } catch (_: java.security.cert.CertificateException) {
        false
    }
}
