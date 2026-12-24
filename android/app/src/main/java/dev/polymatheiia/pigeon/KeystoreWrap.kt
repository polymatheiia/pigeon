package dev.polymatheiia.pigeon

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps a key with an AES key that never leaves the Android Keystore: iv + ciphertext. One place for the database key and
 * the backup key. The AES key is in the phone's security chip (StrongBox) where there is one, under a name of its own
 * beside the ordinary one that older versions made. It may be used while the phone is locked: messages arrive then too.
 */
class KeystoreWrap(
    private val alias: String,
    /** Asks for a key in the chip. Tests have a chip of their own. */
    private val inChip: (KeyGenParameterSpec.Builder) -> Unit = { it.setIsStrongBoxBacked(true) },
) {
    @Volatile private var noChip = false

    /** Made on first use, in the chip if it can be: a chip that is missing or fails is no reason not to go on. */
    fun wrap(key: ByteArray): ByteArray = wrapInChip(key) ?: wrapWith(made(alias), key)

    /** What to keep in place of [wrapped] so that the chip guards [key]; null if it does already or cannot. */
    fun stronger(wrapped: ByteArray, key: ByteArray): ByteArray? {
        if (noChip || runCatching { wrapper(alias + STRONG)?.let { unwrapWith(it, wrapped) } }.getOrNull() != null) return null
        return wrapInChip(key)
    }

    /** Null without a chip, or if it does not give back what it was given. */
    private fun wrapInChip(key: ByteArray): ByteArray? {
        if (noChip) return null
        return try {
            val chip = made(alias + STRONG, inChip)
            wrapWith(chip, key).takeIf { unwrapWith(chip, it).contentEquals(key) }
        } catch (e: StrongBoxUnavailableException) {
            noChip = true
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun wrapWith(wrapper: SecretKey, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrapper) }
        return cipher.iv + cipher.doFinal(key)
    }

    /** Throws if the Keystore no longer has the wrapper or the bytes are not what it wrapped. */
    fun unwrap(wrapped: ByteArray): ByteArray {
        // Which of the two wrapped it shows by itself: the wrong one refuses.
        val wrappers = listOfNotNull(wrapper(alias + STRONG), wrapper(alias))
        check(wrappers.isNotEmpty()) { "The Android Keystore no longer has the key." }
        var failure: Exception? = null
        // The chip is slow and may be busy: that is not a lost key.
        repeat(TRIES) { attempt ->
            if (attempt > 0) Thread.sleep(PAUSE_MS)
            var refused = 0
            for (wrapper in wrappers) {
                try {
                    return unwrapWith(wrapper, wrapped)
                } catch (e: Exception) {
                    if (e is AEADBadTagException) refused++
                    if (failure == null || e !is AEADBadTagException) failure = e
                }
            }
            if (refused == wrappers.size) throw failure!!
        }
        throw failure!!
    }

    private fun unwrapWith(key: SecretKey, wrapped: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, IV_BYTES))
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    fun unwrapOrNull(wrapped: ByteArray): ByteArray? = runCatching { unwrap(wrapped) }.getOrNull()

    private fun wrapper(alias: String): SecretKey? =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as SecretKey?

    /** One at a time in the whole app: a second key of the same name would replace the first, and lose what it had wrapped. */
    private fun made(alias: String, more: (KeyGenParameterSpec.Builder) -> Unit = {}): SecretKey =
        synchronized(making) { wrapper(alias) ?: newWrapper(alias, more) }

    private fun newWrapper(alias: String, more: (KeyGenParameterSpec.Builder) -> Unit): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .also(more)
                    .build(),
            )
            generateKey()
        }

    companion object {
        /** Ends the name of the key that is in the chip. */
        internal const val STRONG = "-strongbox"
        private val making = Any()
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TRIES = 3
        private const val PAUSE_MS = 200L
    }
}
