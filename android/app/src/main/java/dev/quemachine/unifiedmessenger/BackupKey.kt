package dev.quemachine.unifiedmessenger

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The backup's key, which the passphrase made: kept only wrapped by a key that never leaves the Android Keystore,
 * so that the daily run asks for nothing. Never logged, never in the backup folder.
 */
class BackupKey(private val file: File, private val alias: String = ALIAS) {
    fun exists() = file.exists()

    fun save(key: ByteArray) {
        val temporary = File(file.path + ".new")
        FileOutputStream(temporary).use {
            it.write(wrapper.wrap(key))
            it.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** The key, or null if there is none or the Keystore no longer opens it. */
    fun load(): ByteArray? = if (file.exists()) runCatching { wrapper.unwrap(file.readBytes()) }.getOrNull() else null

    fun delete() {
        file.delete()
    }

    private val wrapper = KeystoreWrap(alias)

    companion object {
        private const val ALIAS = "backup-key-wrapper"
    }
}
