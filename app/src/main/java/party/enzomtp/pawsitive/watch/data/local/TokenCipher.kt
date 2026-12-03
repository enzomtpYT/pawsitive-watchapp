package party.enzomtp.pawsitive.watch.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AEAD cipher abstraction for encrypting persisted authentication tokens at rest.
 */
interface TokenCipher {
    fun encrypt(plaintext: String): String?
    fun decrypt(ciphertext: String): String?
}

/**
 * AES-256-GCM AEAD implementation producing `v1:<base64_iv>:<base64_ciphertext_and_tag>`.
 */
class AesGcmTokenCipher(
    private val keyProvider: () -> SecretKey,
    private val keystoreGeneratesIv: Boolean = false,
) : TokenCipher {

    override fun encrypt(plaintext: String): String? {
        if (plaintext.isEmpty()) return ""
        return try {
            val key = keyProvider()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv: ByteArray
            if (keystoreGeneratesIv) {
                cipher.init(Cipher.ENCRYPT_MODE, key)
                iv = cipher.iv
            } else {
                iv = ByteArray(GCM_IV_LENGTH_BYTES).also { secureRandom.nextBytes(it) }
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            }
            val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
            val encoder = Base64.getEncoder()
            "$FORMAT_VERSION:${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
        } catch (_: Exception) {
            null
        }
    }

    override fun decrypt(ciphertext: String): String? {
        if (ciphertext.isEmpty()) return ""
        return try {
            val parts = ciphertext.split(':')
            if (parts.size != 3 || parts[0] != FORMAT_VERSION) return null
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(parts[1])
            val payload = decoder.decode(parts[2])
            if (iv.size != GCM_IV_LENGTH_BYTES || payload.size <= GCM_TAG_LENGTH_BYTES) {
                return null
            }
            val key = keyProvider()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plaintextBytes = cipher.doFinal(payload)
            String(plaintextBytes, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION = "v1"
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
        private val secureRandom = SecureRandom()
    }
}

/**
 * Hardware-backed Android Keystore AES-256-GCM AEAD cipher for persisting the watch PAT.
 */
class AndroidKeyStoreTokenCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : TokenCipher {

    private val lock = Any()
    private val delegate = AesGcmTokenCipher(
        keyProvider = ::getOrCreateSecretKey,
        keystoreGeneratesIv = true,
    )

    override fun encrypt(plaintext: String): String? = delegate.encrypt(plaintext)

    override fun decrypt(ciphertext: String): String? = delegate.decrypt(ciphertext)

    private fun getOrCreateSecretKey(): SecretKey = synchronized(lock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) {
            return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "pawsitive_watch_pat_aead_v1"
    }
}
