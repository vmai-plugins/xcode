package digital.vmstudio.code.core.network.xserver

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.InetSocketAddress
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

@Serializable
data class XServerInfo(
    val product: String = "",
    val protocol: String = "",
    val nodeId: String = "",
    val role: String = "",
    val deviceName: String = "",
    val controlPort: Int = 19091,
    val tlsFingerprint: String = "",
    val deviceKeySha256: String = "",
    val deviceKeySpkiBase64: String = "",
)

@Serializable
data class XServerHeartbeat(
    val protocol: String = "",
    val nodeId: String = "",
    val role: String = "",
    val batteryPercent: Int = -1,
    val batteryCharging: Boolean = false,
    val availableStorageBytes: Long = 0,
    val availableMemoryBytes: Long = 0,
    val timestampMillis: Long = 0,
    val lanAddresses: List<String> = emptyList(),
    val signatureBase64: String = "",
    val publicKeySha256: String = "",
    val publicKeySpkiBase64: String = "",
    val signedPayloadJson: String = "",
)

sealed interface XServerResult<out T> {
    data class Success<T>(val value: T) : XServerResult<T>
    data class Failure(val summary: String, val reason: String? = null) : XServerResult<Nothing>
}

class XServerClient(
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    suspend fun getInfo(
        host: String,
        port: Int = 19091,
        pairingToken: String,
        pinnedTlsSha256: String? = null,
    ): XServerResult<XServerInfo> = request(host, port, pairingToken, pinnedTlsSha256, "/info") { body ->
        json.decodeFromString<XServerInfo>(body)
    }

    suspend fun getHeartbeat(
        host: String,
        port: Int = 19091,
        pairingToken: String,
        pinnedTlsSha256: String? = null,
    ): XServerResult<XServerHeartbeat> = request(host, port, pairingToken, pinnedTlsSha256, "/heartbeat") { body ->
        val root = json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
            ?: throw IllegalArgumentException("Invalid heartbeat response")
        val payloadElement = root["payload"]
            ?: throw IllegalArgumentException("Missing heartbeat payload")
        val payloadJson = root["payloadJson"]?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        } ?: payloadElement.toString()
        val heartbeat = json.decodeFromString<XServerHeartbeat>(payloadJson)
        val signature = root["signature"]?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.orEmpty()
        val publicKeySha256 = root["publicKeySha256"]?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.orEmpty()
        val publicKeySpkiBase64 = root["publicKeySpkiBase64"]?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }.orEmpty()
        heartbeat.copy(
            signatureBase64 = signature,
            publicKeySha256 = publicKeySha256,
            publicKeySpkiBase64 = publicKeySpkiBase64,
            signedPayloadJson = payloadJson,
        )
    }

    private suspend fun <T> request(
        host: String,
        port: Int,
        pairingToken: String,
        pinnedTlsSha256: String?,
        path: String,
        decode: (String) -> T,
    ): XServerResult<T> = withContext(Dispatchers.IO) {
        if (host.isBlank() || host.any { it.isWhitespace() || it in "/?#@" } ||
            pairingToken.isBlank() || pairingToken.any { it.isWhitespace() || it.isISOControl() }
        ) return@withContext XServerResult.Failure("Enter an X-Server IP or hostname and the exact pairing token.")
        var phase = "connect"
        runCatching {
            val trustManager = PinnedTrustManager(pinnedTlsSha256)
            val context = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), java.security.SecureRandom())
            }
            val body = (context.socketFactory.createSocket() as SSLSocket).use { ssl ->
                ssl.soTimeout = 5_000
                ssl.connect(InetSocketAddress(host, port), 5_000)
                phase = "tls"
                ssl.startHandshake()
                phase = "http"
                ssl.outputStream.write(
                    ("GET $path HTTP/1.1\r\n" +
                        "Host: $host:$port\r\n" +
                        "Authorization: Bearer $pairingToken\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8),
                )
                ssl.outputStream.flush()

                val raw = ssl.inputStream.bufferedReader().readText()
                val separator = raw.indexOf("\r\n\r\n")
                require(separator > 0) { "Invalid X-Server HTTP response" }
                val head = raw.substring(0, separator)
                val responseBody = raw.substring(separator + 4)
                val status = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull()
                    ?: throw IllegalStateException("Invalid X-Server status line")
                if (status != 200) {
                    throw HttpStatus(status)
                }
                responseBody
            }
            decode(body)
        }.fold(
            onSuccess = { XServerResult.Success(it) },
            onFailure = { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                val summary = when {
                    trustManagerMismatch(error) -> "X-Server certificate changed. Verify the fingerprint on the device before re-pairing."
                    error is HttpStatus && error.status in setOf(401, 403) ->
                        "X-Server rejected the token. Copy the current pairing token from the phone."
                    error is HttpStatus -> "X-Server returned HTTP ${error.status}. Check the runtime version and port."
                    error is UnknownHostException -> "X-Server hostname could not be resolved. Try its Tailscale IP."
                    phase == "tls" || error is SSLException ->
                        "X-Server TLS handshake failed. Open X-Server on the phone and check the runtime error."
                    error is SocketTimeoutException -> "X-Server timed out. Check Tailscale and that the runtime is active."
                    error is ConnectException || phase == "connect" ->
                        "Could not reach X-Server. Check the host, Tailscale and Start runtime on the phone."
                    else -> "X-Server did not return a valid response. Check the phone runtime."
                }
                XServerResult.Failure(summary)
            },
        )
    }

    private class HttpStatus(val status: Int) : Exception()
    private class FingerprintMismatch : java.security.cert.CertificateException()

    private fun trustManagerMismatch(error: Throwable): Boolean =
        generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }
            .take(8).any { it is FingerprintMismatch }

    private class PinnedTrustManager(
        private val pinnedSha256: String?,
    ) : X509TrustManager {

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificate = chain?.firstOrNull() ?: throw IllegalStateException("Missing server certificate")
            val observed = sha256(certificate)
            if (!pinnedSha256.isNullOrBlank() && pinnedSha256 != observed) {
                throw FingerprintMismatch()
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun sha256(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
        }
    }
}
