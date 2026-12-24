package dev.polymatheiia.pigeon

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Why a profile was not moved in, as the screen words it. Only a wrong passphrase leaves anything to go on with. */
enum class SxMoveFault { WRONG_PASSPHRASE, DAMAGED, NO_SPACE, NEWER, FAILED }

class SxMoveError(val fault: SxMoveFault) : Exception()

/** What the file held, shown before the owner says that the old app is done with. */
data class SxArrived(val name: String, val chats: Int, val others: List<String>, val missing: Int)

/**
 * A profile on its way from the old app's export into [slot]. It is put together in `<slot>.incoming/` under a key of
 * this phone, and takes the slot's place in [install]. Nothing here starts the chat, so no server hears of it and the
 * old app stays usable: the account waits, marked [MOVED], until the owner says that the old app is done with.
 * Whatever fails before [install], and [sweep] after a stop there, leaves nothing of it. The calls block, one at a time.
 */
class SimplexMove(context: Context, val slot: String, private val space: (File) -> Long = File::getUsableSpace) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, slot + INCOMING)
    private val keyFile = File(app.filesDir, "$slot$INCOMING.key")
    private val database = File(dir, Simplex.DATABASE)
    private val temporary = File(dir, SimplexSession.TEMPORARY)
    private var missing = 0

    /** Set once the database is under this phone's key. */
    var arrived: SxArrived? = null
        private set

    /** Takes the export from [source] and has the core unpack it. [size] is its length, or -1. */
    @Synchronized
    fun read(source: InputStream, size: Long) = orNothing {
        erase()
        val files = File(dir, SimplexSession.FILES)
        val assets = File(dir, "assets")
        listOf(files, temporary, File(assets, "wallpapers")).forEach { it.mkdirs() }
        needs(size)
        val archive = File(temporary, "archive.zip")
        archive.outputStream().use(source::copyTo)
        // The core unpacks it, then copies what it unpacked into place.
        needs(2 * unpackedSize(archive))
        withCore(ownKey()) { core ->
            val paths = JSONObject().put("appFilesFolder", files.path).put("appTempFolder", temporary.path)
                .put("appAssetsFolder", assets.path)
            core.send("/set file paths $paths")
            core.send("/_files_encrypt on")
            val asked = JSONObject().put("archivePath", archive.path).put("parentTempDirectory", temporary.path)
            missing = core.send("/_db import $asked").optJSONArray("archiveErrors")?.length() ?: 0
        }
        tidy()
    }

    /** Opens what arrived with the passphrase of the old app and puts it under this phone's key. */
    @Synchronized
    fun unlock(passphrase: String): SxArrived {
        if (passphrase.isEmpty()) throw SxMoveError(SxMoveFault.WRONG_PASSPHRASE)
        orNothing {
            val keys = JSONObject().put("currentKey", passphrase).put("newKey", ownKey())
            try {
                withCore(passphrase) { it.send("/_db encryption $keys") }
            } catch (e: SxOpenError) {
                throw SxMoveError(
                    when (e.type) {
                        "errorNotADatabase" -> SxMoveFault.WRONG_PASSPHRASE
                        "errorMigration" -> SxMoveFault.NEWER
                        else -> SxMoveFault.DAMAGED
                    },
                )
            }
            tidy()
        }
        return orNothing { withCore(ownKey(), ::look) }.also { arrived = it }
    }

    private fun look(core: SxTransport): SxArrived {
        val active = core.send("/u").getJSONObject("user")
        val id = active.getLong("userId")
        val users = core.send("/users").getJSONArray("users")
        val others = (0 until users.length()).map { users.getJSONObject(it).getJSONObject("user") }
            .filter { it.getLong("userId") != id }.map { it.optString("localDisplayName") }
        val filters = JSONObject().put("type", "filters").put("favorite", false).put("unread", false)
        val list = core.send("/_get chats $id pcc=on $filters").getJSONArray("chats")
        val chats = (0 until list.length()).count { sxChat(list.getJSONObject(it).getJSONObject("chatInfo"))?.card == false }
        return SxArrived(active.optString("localDisplayName"), chats, others, missing)
    }

    /**
     * Takes the slot's place. Only for a slot with no profile, and with its core closed. [tor] is the slot's own
     * setting, which stays. The owner accepted the Conditions of use before the file was read.
     */
    @Synchronized
    fun install(tor: Boolean) {
        val what = checkNotNull(arrived) { "Nothing has arrived." }
        File(dir, "added").createNewFile()
        File(dir, "conditions").writeText("accepted")
        if (tor) File(dir, "tor").createNewFile()
        // Last: from here [sweep] finishes what is begun, and the account does not start by itself.
        val words = JSONObject().put("name", what.name).put("chats", what.chats).put("others", JSONArray(what.others))
            .put("missing", what.missing)
        File(dir, MOVED).writeText(words.toString())
        place(app, slot)
        arrived = null
        Accounts.refresh(app)
    }

    @Synchronized
    fun discard() = erase()

    private fun erase() {
        arrived = null
        dir.deleteRecursively()
        keyFile.delete()
    }

    private fun ownKey() = Simplex.keyText(keyFile, File(database.path + "_chat.db"))

    private fun <T> withCore(key: String, work: (SxTransport) -> T): T {
        val core = Simplex.testImport?.invoke(database.path, key) ?: NativeSx.open(database.path, key)
        return try {
            work(core)
        } finally {
            core.close()
        }
    }

    /** The unpacked size, having seen that this is an export and a whole one. */
    private fun unpackedSize(archive: File): Long = ZipFile(archive).use { zip ->
        val entries = zip.entries().toList()
        val names = entries.map { it.name }.toSet()
        if (!names.containsAll(listOf("simplex_v1_chat.db", "simplex_v1_agent.db"))) throw SxMoveError(SxMoveFault.DAMAGED)
        entries.sumOf { maxOf(it.size, 0) }
    }

    private fun needs(bytes: Long) {
        if (bytes.coerceAtLeast(0) + MARGIN > space(dir)) throw SxMoveError(SxMoveFault.NO_SPACE)
    }

    /**
     * What an import leaves lying about: the copy of the file, which holds whatever the old app kept unencrypted, and
     * the core's own copies of the databases.
     */
    private fun tidy() {
        temporary.listFiles()?.forEach { it.deleteRecursively() }
        dir.listFiles { file -> file.name.endsWith(".bak") || file.name.endsWith(".exported") }?.forEach { it.delete() }
    }

    /** Runs [work]; anything but a wrong passphrase takes the whole import with it. */
    private fun <T> orNothing(work: () -> T): T = try {
        work()
    } catch (e: Exception) {
        val fault = (e as? SxMoveError)?.fault ?: faultOf(e)
        if (fault != SxMoveFault.WRONG_PASSPHRASE) erase()
        throw SxMoveError(fault)
    }

    private fun faultOf(e: Exception): SxMoveFault {
        val said = (e as? SxError)?.detail ?: e.message.orEmpty()
        return when {
            FULL.any { said.contains(it, ignoreCase = true) } -> SxMoveFault.NO_SPACE
            e is ZipException -> SxMoveFault.DAMAGED
            e is SxError && e.type == "exception" -> SxMoveFault.DAMAGED
            e is IOException && space(app.filesDir) < MARGIN -> SxMoveFault.NO_SPACE
            else -> SxMoveFault.FAILED
        }
    }

    companion object {
        private const val INCOMING = ".incoming"

        /** In the account's folder while the owner has not said that the old app is done with: what arrived. */
        const val MOVED = "moved"
        private const val MARGIN = 50L shl 20
        private val FULL = listOf("No space left", "ENOSPC", "quota exceeded", "disk is full")

        /** What waits to be confirmed in the account folder [dir], null for nothing. */
        fun arrivedIn(dir: File): SxArrived? {
            val marker = File(dir, MOVED)
            if (!marker.isFile) return null
            val words = runCatching { JSONObject(marker.readText()) }.getOrDefault(JSONObject())
            val others = words.optJSONArray("others") ?: JSONArray()
            return SxArrived(
                words.optString("name"), words.optInt("chats"), List(others.length(), others::getString), words.optInt("missing"),
            )
        }

        /**
         * Puts the incoming folder and its key in the slot's place. The key first: a folder under its final name is
         * never without it. It may be run again after a stop at any step.
         */
        private fun place(context: Context, slot: String) {
            val dir = File(context.filesDir, slot + INCOMING)
            val key = File(context.filesDir, "$slot$INCOMING.key")
            val target = Accounts.dir(context, slot)
            if (key.exists()) check(key.renameTo(File(context.filesDir, "$slot.key"))) { "The profile could not be put in place." }
            check(target.deleteRecursively()) { "The files of the account could not be replaced." }
            check(dir.renameTo(target)) { "The profile could not be put in place." }
        }

        /**
         * What a move that was cut short left, when the app starts: a profile that was being put in place is put there,
         * anything less is deleted, the key first.
         */
        fun sweep(context: Context) {
            for (slot in Accounts.slots(NetworkKind.SIMPLEX)) {
                val dir = File(context.filesDir, slot + INCOMING)
                if (File(dir, MOVED).isFile) {
                    // A failure is left for the next start: this is the only copy that may be left.
                    runCatching { place(context, slot) }
                    continue
                }
                File(context.filesDir, "$slot$INCOMING.key").delete()
                dir.deleteRecursively()
            }
        }
    }
}
