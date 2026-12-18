package dev.quemachine.unifiedmessenger

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The backup's key, which the passphrase made: kept only wrapped by a key that never leaves the Android Keystore,
 * so that the daily run asks for nothing. Never logged, never in the backup folder.
 */
class BackupKey(private val file: File, private val alias: String = ALIAS) {
    fun exists() = file.exists()

    fun save(key: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, wrapper() ?: newWrapper()) }
        val temporary = File(file.path + ".new")
        FileOutputStream(temporary).use {
            it.write(cipher.iv + cipher.doFinal(key))
            it.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** The key, or null if there is none or the Keystore no longer opens it. */
    fun load(): ByteArray? = runCatching {
        if (!file.exists()) return null
        val wrapped = file.readBytes()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrapper() ?: return null, GCMParameterSpec(128, wrapped, 0, IV_BYTES))
        cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }.getOrNull()

    fun delete() {
        file.delete()
    }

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

    companion object {
        private const val ALIAS = "backup-key-wrapper"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
    }
}
