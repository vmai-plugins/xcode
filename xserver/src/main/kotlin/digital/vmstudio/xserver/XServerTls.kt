package digital.vmstudio.xserver

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.security.auth.x500.X500Principal

/** Device-keystore-backed TLS identity; clients must pin [fingerprintSha256]. */
internal class XServerTls(context: android.content.Context) {
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    private val alias = "xserver_tls_${XServerIdentity.nodeId(context)}"

    val certificate: X509Certificate
        get() = keyStore.getCertificate(alias) as X509Certificate

    val fingerprintSha256: String
        get() {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            return "SHA256:" + android.util.Base64.encodeToString(
                digest,
                android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
            )
        }

    init {
        ensureKeyPair()
    }

    fun createServerSocket(port: Int): SSLServerSocket {
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, null)
        }.keyManagers
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(keyManagers, null, SecureRandom())
        }
        return (sslContext.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            reuseAddress = true
            bind(java.net.InetSocketAddress(port))
        }
    }

    private fun ensureKeyPair() {
        if (keyStore.containsAlias(alias)) return
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val now = System.currentTimeMillis()
        generator.initialize(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=X-Server"))
                .setCertificateSerialNumber(BigInteger.valueOf(now.coerceAtLeast(1L)))
                .setCertificateNotBefore(Date(now - CERTIFICATE_BACKDATE_MILLIS))
                .setCertificateNotAfter(Date(now + CERTIFICATE_VALIDITY_MILLIS))
                .setUserAuthenticationRequired(false)
                .build(),
        )
        generator.generateKeyPair()
        keyStore.load(null)
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val CERTIFICATE_BACKDATE_MILLIS = 60_000L
        const val CERTIFICATE_VALIDITY_MILLIS = 10L * 365 * 24 * 60 * 60 * 1000
    }
}
