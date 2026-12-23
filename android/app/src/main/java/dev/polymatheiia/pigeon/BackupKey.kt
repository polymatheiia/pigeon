package dev.polymatheiia.pigeon

import android.security.keystore.KeyGenParameterSpec
import java.io.File

/**
 * The backup's key, which the passphrase made: kept only wrapped by a key that never leaves the Android Keystore,
 * so that the daily run asks for nothing. Never logged, never in the backup folder.
 */
class BackupKey(private val file: File, alias: String = ALIAS, chip: ((KeyGenParameterSpec.Builder) -> Unit)? = null) {
    fun exists() = file.exists()

    fun save(key: ByteArray) = DatabaseKey.write(file, wrapper.wrap(key))

    /** The key, or null if there is none or the Keystore no longer opens it. */
    fun load(): ByteArray? = if (file.exists()) runCatching { DatabaseKey.open(file, wrapper) }.getOrNull() else null

    fun delete() {
        file.delete()
    }

    private val wrapper = if (chip == null) KeystoreWrap(alias) else KeystoreWrap(alias, chip)

    companion object {
        private const val ALIAS = "backup-key-wrapper"
    }
}
