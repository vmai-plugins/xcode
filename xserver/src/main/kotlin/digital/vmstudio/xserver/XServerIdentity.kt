package digital.vmstudio.xserver

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.os.Build
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object XServerIdentity {
    private const val PREFS = "xserver_identity"
    private const val KEY_NODE_ID = "node_id"
    private const val KEY_PAIRING_TOKEN = "pairing_token_enc"
    private const val LEGACY_PAIRING_TOKEN = "pairing_token"
    private const val KEY_ALIAS = "xserver_pairing_aes_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val DEVICE_KEY_ALIAS = "xserver_device_signing_v1"
    private const val ROLE_HOST = "HOST"
    private const val ROLE_WORKER = "WORKER"
    private const val ROLE_REPLICA = "REPLICA"
    private const val ROLE_EDGE = "EDGE"

    fun nodeId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_NODE_ID, null)?.takeIf { it.isNotBlank() }
            ?: XServerIdentityRules.newNodeId().also {
                prefs.edit().putString(KEY_NODE_ID, it).apply()
            }
    }

    fun pairingToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_PAIRING_TOKEN, null)?.takeIf { it.isNotBlank() }?.let { encrypted ->
            runCatching { decrypt(encrypted) }.getOrNull()?.let { return it }
        }

        val legacy = prefs.getString(LEGACY_PAIRING_TOKEN, null)?.takeIf { it.isNotBlank() }
        val token = if (legacy != null) {
            legacy
        } else {
            XServerIdentityRules.newPairingToken()
        }
        val encrypted = encrypt(token)
        prefs.edit()
            .putString(KEY_PAIRING_TOKEN, encrypted)
            .remove(LEGACY_PAIRING_TOKEN)
            .commit()
        return token
    }

    fun rotatePairingToken(context: Context): String {
        val token = XServerIdentityRules.newPairingToken()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PAIRING_TOKEN, encrypt(token))
            .remove(LEGACY_PAIRING_TOKEN)
            .commit()
        return token
    }

    fun role(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return XServerIdentityRules.normalizeRole(prefs.getString("role", ROLE_WORKER))
    }

    fun setRole(context: Context, role: String) {
        val normalized = XServerIdentityRules.normalizeRole(role)
        require(normalized == role.uppercase().trim()) { "Unsupported X-Server role" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("role", normalized).apply()
    }

    fun productName(): String = "X-Server"

    fun deviceName(): String = Build.MANUFACTURER.trim().replaceFirstChar(Char::titlecase) + " " + Build.MODEL.trim()

    fun devicePublicKeySha256(context: Context): String {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val publicKey = keyStore.getCertificate(DEVICE_KEY_ALIAS)?.publicKey
            ?: deviceSigningKeyPair(context).public
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
        return Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun devicePublicKeySpkiBase64(context: Context): String {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val publicKey = keyStore.getCertificate(DEVICE_KEY_ALIAS)?.publicKey
            ?: deviceSigningKeyPair(context).public
        return Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    fun signPayload(context: Context, payload: String): String {
        val privateKey = deviceSigningKeyPair(context).private
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(payload.toByteArray(Charsets.UTF_8))
        }
        return Base64.encodeToString(signature.sign(), Base64.NO_WRAP)
    }

    private fun deviceSigningKeyPair(context: Context): java.security.KeyPair {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingPrivate = keyStore.getKey(DEVICE_KEY_ALIAS, null) as? java.security.PrivateKey
        val existingCertificate = keyStore.getCertificate(DEVICE_KEY_ALIAS)
        if (existingPrivate != null && existingCertificate != null) {
            return java.security.KeyPair(existingCertificate.publicKey, existingPrivate)
        }

        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(
                DEVICE_KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKeyPair()
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(cipher.iv.size + encrypted.size)
        cipher.iv.copyInto(combined)
        encrypted.copyInto(combined, cipher.iv.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val combined = runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrElse {
            throw IllegalArgumentException("Stored pairing token is invalid")
        }
        require(combined.size > IV_BYTES) { "Stored pairing token is invalid" }
        val iv = combined.copyOfRange(0, IV_BYTES)
        val body = combined.copyOfRange(IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            return cipher.doFinal(body).toString(Charsets.UTF_8)
        } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                keyStore.deleteEntry(KEY_ALIAS)
            }
            throw IllegalArgumentException("Stored pairing token is invalid")
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = runCatching { keyStore.getKey(KEY_ALIAS, null) as? SecretKey }.getOrNull()
        existing?.let { return it }

        runCatching { keyStore.deleteEntry(KEY_ALIAS) }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .setInvalidatedByBiometricEnrollment(false)
                .build(),
        )
        return generator.generateKey()
    }
}
