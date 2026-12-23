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
    fun loadOrMake(keyFile: File): ByteArray {
        if (keyFile.exists()) return unwrap(keyFile.readBytes())
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val temporary = File(keyFile.path + ".new")
        FileOutputStream(temporary).use {
            it.write(wrapper.wrap(key))
            it.fd.sync()
        }
        Files.move(temporary.toPath(), keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return key
    }

    private fun unwrap(wrapped: ByteArray): ByteArray = wrapper.unwrap(wrapped)
}
