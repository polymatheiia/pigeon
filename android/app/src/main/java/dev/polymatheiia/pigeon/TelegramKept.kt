package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The files of Telegram's messages and the pictures of its chats, sealed. TDLib keeps what it downloads plainly, so each
 * file is moved here once it is there. The name is made of who it belongs to (a message, or a chat's picture) and which
 * file it is, both hashed: the directory does not say which chats there are. It reads and writes files: not for the main
 * thread, except [find].
 */
internal class TelegramKept(private val context: Context, private val dir: File) {
    /** One file is sealed once, however many ask for it at the same time. */
    private val locks = Array(8) { Any() }

    /** The sealed file of [owner], or null. [unique] is TDLib's lasting name of the file, "" while it is still going out. */
    fun find(owner: String, unique: String): File? = target(owner, unique).takeIf { it.isFile }

    /** As [find], and the same file kept for another message counts too: it is copied. */
    fun findAny(owner: String, unique: String): File? = synchronized(lock(unique)) { existing(owner, unique) }

    /**
     * Seals the plain file for [owner], in place of any other it had. Null when neither the plain file nor a sealed one is
     * there. Throws an IOException when it cannot be written: the plain file is left alone.
     */
    fun keep(owner: String, unique: String, plain: File): File? = synchronized(lock(unique)) {
        existing(owner, unique) ?: if (plain.isFile) seal(owner, unique, plain) else null
    }

    private fun existing(owner: String, unique: String): File? {
        find(owner, unique)?.let { found ->
            // One that does not open is of no use to anybody: it is fetched again.
            if (runCatching { Vault.open(context, found).close() }.isSuccess) return found
            found.delete()
        }
        if (unique.isEmpty()) return null
        // The content is bound to the name, so it is sealed anew and not copied as it is.
        val same = files().firstOrNull { it.name.endsWith("-" + hash(unique) + Vault.SUFFIX) } ?: return null
        return try {
            seal(owner, unique, same)
        } catch (e: IOException) {
            null
        }
    }

    private fun seal(owner: String, unique: String, from: File): File {
        dir.mkdirs()
        val to = target(owner, unique)
        Vault.write(context, to) { out -> Vault.open(context, from).stream().use { it.copyTo(out, 64 * 1024) } }
        files().filter { it.name.startsWith(hash(owner) + "-") && it.name != to.name }.forEach { it.delete() }
        return to
    }

    fun forget(owners: Collection<String>) = of(owners).forEach { it.delete() }

    /** They were looked at: they are the last to go when there is no room. */
    fun touch(owners: Collection<String>) {
        val now = System.currentTimeMillis()
        of(owners).forEach { it.setLastModified(now) }
    }

    /** Deletes what was used longest ago until the rest fits in [size] bytes. */
    fun trim(size: Long) {
        var used = 0L
        // The time is read once: another thread may be using a file meanwhile.
        for ((file, _) in files().map { it to it.lastModified() }.sortedByDescending { it.second }) {
            used += file.length()
            if (used > size) file.delete()
        }
    }

    fun clear() {
        dir.deleteRecursively()
    }

    private fun of(owners: Collection<String>): List<File> {
        val names = owners.map(::hash).toSet()
        return files().filter { it.name.substringBefore('-') in names }
    }

    private fun files() = dir.listFiles().orEmpty().filter { it.name.endsWith(Vault.SUFFIX) }
    private fun target(owner: String, unique: String) = File(dir, hash(owner) + "-" + hash(unique) + Vault.SUFFIX)
    private fun lock(unique: String) = locks[Math.floorMod(unique.hashCode(), locks.size)]

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .take(16).joinToString("") { "%02x".format(it) }
}
