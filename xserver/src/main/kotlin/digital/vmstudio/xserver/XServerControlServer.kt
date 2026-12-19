package digital.vmstudio.xserver

import android.content.Context
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

internal class XServerControlServer(
    private val context: Context,
    private val onStateChanged: (listening: Boolean, error: String?, tlsFingerprint: String?) -> Unit = { _, _, _ -> },
) {

    companion object {
        const val PORT = 19091
        private const val SOCKET_TIMEOUT_MILLIS = 5_000
        private const val MAX_CLIENT_THREADS = 4
        private const val CLIENT_QUEUE_CAPACITY = 24
        private const val INITIAL_RETRY_DELAY_MILLIS = 500L
        private const val MAX_RETRY_DELAY_MILLIS = 30_000L
    }

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var tlsFingerprint: String? = null
        private set

    private val lifecycleLock = Any()
    private val clients = ThreadPoolExecutor(
        2,
        MAX_CLIENT_THREADS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(CLIENT_QUEUE_CAPACITY),
        ThreadPoolExecutor.AbortPolicy(),
    )

    fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            Thread({ serveWithRetry() }, "xserver-control").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            running = false
            runCatching { serverSocket?.close() }
            serverSocket = null
            clients.shutdownNow()
        }
    }

    private fun serveWithRetry() {
        var retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
        while (running) {
            try {
                val tls = XServerTls(context)
                tlsFingerprint = tls.fingerprintSha256
                val socket = tls.createServerSocket(PORT)
                serverSocket = socket
                lastError = null
                onStateChanged(true, null, tlsFingerprint)
                retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS

                while (running) {
                    val client = runCatching { socket.accept() as SSLSocket }.getOrNull() ?: break
                    try {
                        clients.execute { handleClient(client) }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        runCatching { client.close() }
                    }
                }
            } catch (error: Exception) {
                if (running) {
                    lastError = error.message ?: error.javaClass.simpleName
                    onStateChanged(false, lastError, tlsFingerprint)
                }
            } finally {
                runCatching { serverSocket?.close() }
                serverSocket = null
                onStateChanged(false, lastError, tlsFingerprint)
            }

            if (running) {
                try {
                    Thread.sleep(retryDelayMillis)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(MAX_RETRY_DELAY_MILLIS)
            }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        socket.soTimeout = SOCKET_TIMEOUT_MILLIS
        var handshakeComplete = false
        runCatching {
            socket.use { client ->
                client.startHandshake()
                handshakeComplete = true
                val writer = OutputStreamWriter(client.outputStream, Charsets.UTF_8)
                val request = when (val parsed = XServerHttpParser.read(client.inputStream)) {
                    is XServerParseResult.Rejected -> {
                        sendJson(writer, parsed.status, "{\"error\":\"${parsed.code}\"}")
                        writer.flush()
                        return@use
                    }
                    is XServerParseResult.Request -> parsed.value
                }

                if (request.method != "GET") {
                    sendJson(writer, 405, "{\"error\":\"method_not_allowed\"}")
                    writer.flush()
                    return@use
                }

                val supplied = request.headers["authorization"]
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substringAfter(' ')
                    ?.trim()
                    .orEmpty()
                val expected = XServerIdentity.pairingToken(context)
                if (!MessageDigest.isEqual(
                        supplied.toByteArray(Charsets.UTF_8),
                        expected.toByteArray(Charsets.UTF_8),
                    )
                ) {
                    sendJson(writer, 401, "{\"error\":\"unauthorized\"}")
                    writer.flush()
                    return@use
                }

                val response = when (request.path) {
                    "/health" -> healthJson()
                    "/info" -> infoJson()
                    "/heartbeat" -> heartbeatJson()
                    "/capabilities" -> capabilitiesJson()
                    else -> "{\"error\":\"not_found\"}" to 404
                }

                sendJson(writer, response.second, response.first)
                writer.flush()
            }
        }.onFailure { error ->
            val stage = if (handshakeComplete) "Request" else "TLS handshake"
            val detail = "$stage failed (${error.javaClass.simpleName})"
            android.util.Log.w("XServerControl", detail, error)
            context.getSharedPreferences(XServerRuntimeService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(XServerRuntimeService.KEY_LAST_ERROR, detail).apply()
        }
    }

    private fun healthJson(): Pair<String, Int> {
        val health = XServerHealthReader.read(context)
        val json = buildString {
            append('{')
            append("\"nodeId\":\"${jsonEscape(health.nodeId)}\",")
            append("\"role\":\"${jsonEscape(health.role)}\",")
            append("\"deviceName\":\"${jsonEscape(health.deviceName)}\",")
            append("\"androidVersion\":\"${jsonEscape(health.androidVersion)}\",")
            append("\"apiLevel\":${health.apiLevel},")
            append("\"uptimeMillis\":${health.uptimeMillis},")
            append("\"batteryPercent\":${health.batteryPercent},")
            append("\"batteryCharging\":${health.batteryCharging},")
            append("\"batteryTemperatureC\":${health.batteryTemperatureC},")
            append("\"totalStorageBytes\":${health.totalStorageBytes},")
            append("\"availableStorageBytes\":${health.availableStorageBytes},")
            append("\"totalMemoryBytes\":${health.totalMemoryBytes},")
            append("\"availableMemoryBytes\":${health.availableMemoryBytes},")
            append("\"lanAddresses\":[")
            append(health.lanAddresses.joinToString(",") { "\"${jsonEscape(it)}\"" })
            append(']')
            append('}')
        }
        return json to 200
    }

    private fun infoJson(): Pair<String, Int> {
        val health = XServerHealthReader.read(context)
        val fingerprint = tlsFingerprint.orEmpty()
        val deviceKeySha256 = XServerIdentity.devicePublicKeySha256(context)
        val deviceKeySpki = XServerIdentity.devicePublicKeySpkiBase64(context)
        val json = "{\"product\":\"X-Server\",\"protocol\":\"xserver-v1\",\"nodeId\":\"${jsonEscape(health.nodeId)}\",\"role\":\"${jsonEscape(health.role)}\",\"deviceName\":\"${jsonEscape(health.deviceName)}\",\"controlPort\":$PORT,\"tlsFingerprint\":\"${jsonEscape(fingerprint)}\",\"deviceKeySha256\":\"${jsonEscape(deviceKeySha256)}\",\"deviceKeySpkiBase64\":\"${jsonEscape(deviceKeySpki)}\"}"
        return json to 200
    }

    private fun heartbeatJson(): Pair<String, Int> {
        val health = XServerHealthReader.read(context)
        val payload = buildString {
            append('{')
            append("\"protocol\":\"xserver-v1\",")
            append("\"nodeId\":\"${jsonEscape(health.nodeId)}\",")
            append("\"role\":\"${jsonEscape(health.role)}\",")
            append("\"batteryPercent\":${health.batteryPercent},")
            append("\"batteryCharging\":${health.batteryCharging},")
            append("\"availableStorageBytes\":${health.availableStorageBytes},")
            append("\"availableMemoryBytes\":${health.availableMemoryBytes},")
            append("\"timestampMillis\":${System.currentTimeMillis()},")
            append("\"lanAddresses\":[")
            append(health.lanAddresses.joinToString(",") { "\"${jsonEscape(it)}\"" })
            append("]}")
        }
        val signature = XServerIdentity.signPayload(context, payload)
        val publicKeySha256 = XServerIdentity.devicePublicKeySha256(context)
        val publicKeySpki = XServerIdentity.devicePublicKeySpkiBase64(context)
        val json = "{\"payload\":$payload,\"payloadJson\":${org.json.JSONObject.quote(payload)},\"signature\":\"${jsonEscape(signature)}\",\"publicKeySha256\":\"${jsonEscape(publicKeySha256)}\",\"publicKeySpkiBase64\":\"${jsonEscape(publicKeySpki)}\"}"
        return json to 200
    }

    private fun capabilitiesJson(): Pair<String, Int> {
        val health = XServerHealthReader.read(context)
        val json = "{\"capabilities\":[${health.capabilities.joinToString(",") { "\"${jsonEscape(it)}\"" }}]}"
        return json to 200
    }

    private fun sendJson(writer: java.io.Writer, statusCode: Int, body: String) {
        val statusText = when (statusCode) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            431 -> "Request Header Fields Too Large"
            else -> "Error"
        }
        writer.append("HTTP/1.1 $statusCode $statusText\r\n")
        writer.append("Content-Type: application/json\r\n")
        writer.append("Cache-Control: no-store\r\n")
        writer.append("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n")
        writer.append("Connection: close\r\n\r\n")
        writer.append(body)
    }

    private fun jsonEscape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

}
