package dev.quemachine.unifiedmessenger

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Wraps a key with an AES key that never leaves the Android Keystore: iv + ciphertext. One place for the database key and the backup key. */
class KeystoreWrap(private val alias: String) {
    /** Made on first use. */
    fun wrap(key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrapper() ?: newWrapper()) }
        return cipher.iv + cipher.doFinal(key)
    }

    /** Throws if the Keystore no longer has the wrapper or the bytes are not what it wrapped. */
    fun unwrap(wrapped: ByteArray): ByteArray {
        val key = checkNotNull(wrapper()) { "The Android Keystore no longer has the key." }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, IV_BYTES))
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    fun unwrapOrNull(wrapped: ByteArray): ByteArray? = runCatching { unwrap(wrapped) }.getOrNull()

    private fun wrapper(): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as SecretKey?

    private fun newWrapper(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
