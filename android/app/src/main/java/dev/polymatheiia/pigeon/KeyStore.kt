package dev.polymatheiia.pigeon

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/**
 * The database key: 32 random bytes, stored only wrapped by a key that never
 * leaves the Android Keystore.
 */
object DatabaseKey {
    private const val ALIAS = "database-key-wrapper"
    private val wrapper = KeystoreWrap(ALIAS)

    /**
     * Returns the key, making it on first run. Throws rather than ever making a
     * second one: the database would be lost, and with it the login.
     */
    fun load(keyFile: File, database: File): ByteArray {
        check(keyFile.exists() || !database.exists()) { "There is a database but its key is missing." }
        return loadOrMake(keyFile)
    }

    /** Returns the key in the file, or makes one if there is no file. A key that cannot be unwrapped is an error. */
    fun loadOrMake(keyFile: File, wrapper: KeystoreWrap = this.wrapper): ByteArray {
        if (keyFile.exists()) return open(keyFile, wrapper)
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        write(keyFile, wrapper.wrap(key))
        return key
    }

    /** The key in the file, which is there. A key that the security chip could guard and does not yet is wrapped anew. */
    internal fun open(keyFile: File, wrapper: KeystoreWrap): ByteArray {
        val wrapped = keyFile.readBytes()
        val key = wrapper.unwrap(wrapped)
        // The key stays the same, only what guards it changes. If that fails the file is as it was.
        runCatching { wrapper.stronger(wrapped, key)?.let { write(keyFile, it) } }
        return key
    }

    /** The file is the old one or the new one, never half of one. */
    internal fun write(keyFile: File, wrapped: ByteArray) {
        val temporary = File(keyFile.path + ".new")
        FileOutputStream(temporary).use {
            it.write(wrapped)
            it.fd.sync()
        }
        Files.move(temporary.toPath(), keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
}
