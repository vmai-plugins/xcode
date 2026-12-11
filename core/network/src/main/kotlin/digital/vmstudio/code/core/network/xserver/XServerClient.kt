package digital.vmstudio.code.core.network.xserver

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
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
        runCatching {
            val trustManager = PinnedTrustManager(pinnedTlsSha256)
            val context = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), java.security.SecureRandom())
            }
            val socket = context.socketFactory.createSocket() as SSLSocket
            socket.soTimeout = 5_000
            socket.connect(InetSocketAddress(host, port), 5_000)
            socket.startHandshake()

            if (pinnedTlsSha256.isNullOrBlank()) {
                val peer = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: throw IllegalStateException("X-Server did not present a certificate")
                trustManager.observe(peer)
            }

            val body = socket.use { ssl ->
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
                    throw IllegalStateException("X-Server returned HTTP $status")
                }
                responseBody
            }
            decode(body)
        }.fold(
            onSuccess = { XServerResult.Success(it) },
            onFailure = { error -> XServerResult.Failure("Could not contact X-Server", error.message) },
        )
    }

    private class PinnedTrustManager(
        private val pinnedSha256: String?,
    ) : X509TrustManager {

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificate = chain?.firstOrNull() ?: throw IllegalStateException("Missing server certificate")
            val observed = sha256(certificate)
            if (!pinnedSha256.isNullOrBlank() && pinnedSha256 != observed) {
                throw IllegalStateException("X-Server certificate fingerprint mismatch")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        fun observe(certificate: X509Certificate) {
            checkServerTrusted(arrayOf(certificate), "TLS")
        }

        private fun sha256(certificate: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
        }
    }
}
