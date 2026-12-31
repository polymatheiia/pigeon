package dev.polymatheiia.pigeon

import android.content.Context
import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val SCRUB_PAGE = 500
private const val STARTING_WAIT_MS = 60_000L

/** A backup of a profile that was refused, in words that name nothing. */
class SxBackupError(message: String, val refusal: Boolean = false) : Exception(message)

/**
 * A SimpleX profile in the backup folder, under the name of the account that first backed it up: the core's export of
 * its databases, which stay under the database's own key, that key sealed with the backup's, and the files the core
 * keeps encrypted. Everything that is staged is under `<slot>.backup/`, and gone when the run ends.
 */
object SimplexBackup {
    private fun work(context: Context, slot: String) = File(context.filesDir, "$slot.backup")

    /** A run holds an account's lane while it reads it, and so does its removal. */
    private val lanes = ConcurrentHashMap<String, Any>()
    private val leaving = ConcurrentHashMap.newKeySet<String>()

    /** The account whose set is going into the folder, "" for none. */
    @Volatile private var uploading = ""

    private fun lane(slot: String) = lanes.getOrPut(slot) { Any() }

    /**
     * Runs [work], which takes the account of [slot] off the phone, once no run is at it: a run that is, is told to stop,
     * so that the folder is not given a set that is missing what was just deleted. Blocks, and not on the main thread.
     */
    fun <T> removing(slot: String, work: () -> T): T {
        leaving.add(slot)
        return try {
            if (uploading == slot) Mobile.cancelBlobs()
            synchronized(lane(slot), work)
        } finally {
            leaving.remove(slot)
        }
    }

    /** Whole or not at all: half a number would pass for another profile's. */
    private fun write(file: File, text: String) {
        val temp = File(file.path + ".tmp")
        temp.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** Deletes what a run that was cut short left. */
    fun sweep(context: Context) = Accounts.slots(NetworkKind.SIMPLEX).forEach { clear(context, it) }

    fun clear(context: Context, slot: String) {
        work(context, slot).deleteRecursively()
    }

    /** Which profile this is, the same on every phone it is restored to. "" for one that was never backed up. */
    fun id(dir: File): String = File(dir, ID).takeIf { it.isFile }?.readText().orEmpty()

    fun identify(dir: File, id: String, scope: String) {
        write(File(dir, ID), id)
        write(File(dir, SCOPE), scope)
    }

    private const val ID = "backup-id"
    private const val SCOPE = "backup-scope"

    /**
     * Backs up every account that is running. One that waits for the owner, or has no profile, is left as the folder
     * has it: nothing of it is written.
     */
    fun all(
        context: Context, sources: List<SimplexSource>, folder: BackupFolder, key: ByteArray, keep: Boolean,
        stopped: () -> Boolean,
    ): Result {
        var failure: String? = null
        var refusal: String? = null
        var held: String? = null
        for (source in sources) {
            if (stopped()) return Result(Backup.STOPPED)
            val session = source.session
            val end = System.currentTimeMillis() + STARTING_WAIT_MS
            while (session.state.phase == SxPhase.STARTING && System.currentTimeMillis() < end && !stopped()) Thread.sleep(100)
            var saved = false
            var why = "it is not running"
            val problem = when (session.state.phase) {
                SxPhase.READY -> try {
                    one(context, session, folder, key, keep, stopped)
                    saved = true
                    null
                } catch (e: Exception) {
                    why = words(e)
                    if (refused(e)) refusal = refusal ?: why
                    why.takeUnless { refused(e) }
                }
                SxPhase.STARTING, SxPhase.STOPPED -> "SimpleX was not running"
                SxPhase.NEEDS_PROFILE, SxPhase.MOVED, SxPhase.RESTORED -> null
            }
            if (stopped()) return Result(Backup.STOPPED)
            failure = failure ?: problem
            // Its older backup is all there is, so it stays; that it holds what is to be left out is said.
            if (!keep && !saved && holdsTimed(context, session, folder, key)) held = held ?: why
        }
        return Result(failure, refusal, held)
    }

    /** Why a run did not finish, and why a profile was turned down although nothing went wrong; null for neither. */
    data class Result(val failure: String? = null, val refusal: String? = null, val held: String? = null)

    /** Whether the folder has, for this account's own profile, a backup made with disappearing messages in it. */
    private fun holdsTimed(context: Context, session: SimplexSession, folder: BackupFolder, key: ByteArray): Boolean {
        val profile = id(session.dir)
        if (profile.isEmpty()) return false
        val staging = File(context.cacheDir, "sx-held")
        return try {
            val said = Mobile.blobsInfoWithKey(folder, key, scope(session), staging.path)
            said.isNotEmpty() && JSONObject(said).let { it.optString("owner") == profile && it.optBoolean("disappearing") }
        } catch (e: Exception) {
            // The folder cannot be read: what it was last seen to hold stands.
            BackupSettings(context).timedHeld.isNotEmpty()
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun scope(session: SimplexSession): String = File(session.dir, SCOPE).takeIf { it.isFile }?.readText() ?: session.slot

    /** Left out on purpose, so that it stays out at every run until the owner changes something. */
    private fun refused(e: Throwable) =
        (e is SxBackupError && e.refusal) || e.message?.startsWith(Mobile.BackupOtherProfile) == true

    /** What went wrong, without what the error said, unless the words are ours: the core's may name a chat. */
    private fun words(e: Throwable): String = when {
        e is SxBackupError -> e.message.orEmpty()
        e.message?.startsWith(Mobile.BackupOtherProfile) == true ->
            "the folder already holds the SimpleX backup of another profile for this account, which was left as it is"
        else -> "SimpleX: " + e.javaClass.simpleName
    }

    private fun one(context: Context, session: SimplexSession, folder: BackupFolder, key: ByteArray, keep: Boolean, stopped: () -> Boolean) {
        val app = context.applicationContext
        val slot = session.slot
        synchronized(lane(slot)) {
            val ended = { stopped() || slot in leaving }
            // Removed since it was listed: nothing of it is read, and no key is made for it.
            if (ended() || !File(session.dir, Simplex.DATABASE + "_chat.db").exists()) return
            val work = work(app, slot)
            work.deleteRecursively()
            try {
                check(work.mkdirs()) { "no room to work in" }
                // Whose it is, and under which key, before anything can change it.
                val secret = Simplex.key(app, slot)
                val profile = id(session.dir).ifEmpty { UUID.randomUUID().toString() }
                // A backup that is damaged, or another profile's, is left as it is and another scope is taken.
                val scope = Mobile.pickBlobScope(
                    folder, key, profile, scope(session), JSONArray(Accounts.slots(NetworkKind.SIMPLEX)).toString(),
                    File(work, "pick").path,
                )
                val title = session.state.name
                val tor = session.tor
                val live = File(work, "live.zip")
                session.export(live, work)
                if (ended()) return
                var archive = live
                var files = File(session.dir, SimplexSession.FILES).listFiles()?.filter { it.isFile }.orEmpty()
                if (!keep) {
                    archive = File(work, "scrubbed.zip")
                    val referred = scrub(app, work, live, archive, secret, ended)
                    if (!live.delete()) throw SxBackupError("SimpleX: a working copy could not be deleted")
                    files = files.filter { it.name in referred }
                }
                if (ended()) return
                identify(session.dir, profile, scope)
                val set = JSONObject().put("owner", profile).put("title", title).put("disappearing", keep)
                    .put("tor", if (tor) "on" else "off")
                    .put("archive", archive.path)
                    .put("files", JSONArray(files.map { JSONObject().put("name", it.name).put("path", it.path) }))
                val sealed = secret.toByteArray(Charsets.UTF_8)
                try {
                    uploading = slot
                    if (ended()) return
                    Mobile.backupBlobs(folder, key, scope, File(work, "stage").path, set.toString(), sealed)
                } catch (e: Exception) {
                    // Cut off by the removal of the account, which is not a failure of the backup.
                    if (slot !in leaving) throw e
                } finally {
                    uploading = ""
                    sealed.fill(0)
                }
            } finally {
                work.deleteRecursively()
            }
        }
    }

    /**
     * Puts [live] into a database of its own that reaches no server, deletes every message that disappears, and every
     * one that quotes such a message, and exports that to [scrubbed]. Returns the names of the files the messages that
     * are left refer to. Anything it cannot see through fails the whole run: the backup then stays as it was.
     */
    private fun scrub(
        context: Context, work: File, live: File, scrubbed: File, key: String, stopped: () -> Boolean,
    ): Set<String> {
        val dir = File(work, "scratch")
        val path = File(dir, Simplex.DATABASE).path
        val files = File(dir, "files")
        val temporary = File(dir, "tmp")
        val assets = File(dir, "assets")
        listOf(files, temporary, File(assets, "wallpapers")).forEach { it.mkdirs() }
        val paths = "/set file paths " + JSONObject().put("appFilesFolder", files.path)
            .put("appTempFolder", temporary.path).put("appAssetsFolder", assets.path)
        fun <T> core(key: String, use: (SxTransport) -> T): T {
            val opened = Simplex.testImport?.invoke(path, key) ?: NativeSx.open(path, key)
            return try {
                opened.send(paths)
                use(opened)
            } finally {
                opened.close()
            }
        }
        // As a moved profile comes in: into a database of any key, which then has the export's own.
        core(UUID.randomUUID().toString()) {
            val asked = JSONObject().put("archivePath", live.path).put("parentTempDirectory", temporary.path)
            if ((it.send("/_db import $asked").optJSONArray("archiveErrors")?.length() ?: 0) != 0) {
                throw SxBackupError("SimpleX: the working copy is not whole")
            }
        }
        return core(key) { sx ->
            sx.send("/_files_encrypt on")
            SimplexSession.cutOff(sx)
            sx.send("/_start main=off")
            // A command acts on the profile that is shown, and no other has been seen to be reachable.
            if (sx.send("/users").getJSONArray("users").length() != 1) {
                throw SxBackupError("SimpleX: with several profiles, disappearing messages cannot be left out", refusal = true)
            }
            val user = sx.send("/u").getJSONObject("user").getLong("userId")
            // Every message of the profile, newest page first: of all chats at once, and of the threads inside a group,
            // which reading a group's chat leaves out. The order is by time, so the next page is asked from the first
            // entry, whatever its number.
            fun items(each: (JSONObject, JSONObject) -> Unit) {
                val asked = HashSet<Long>()
                var from = ""
                while (true) {
                    if (stopped()) throw SxBackupError(Backup.STOPPED)
                    val page = sx.send("/_get items ${from}count=$SCRUB_PAGE").getJSONArray("chatItems")
                    if (page.length() == 0) return
                    for (i in 0 until page.length()) {
                        val entry = page.getJSONObject(i)
                        each(entry.getJSONObject("chatInfo"), entry.getJSONObject("chatItem"))
                    }
                    val oldest = sxItemID(page.getJSONObject(0).getJSONObject("chatItem"))
                    if (oldest <= 0 || !asked.add(oldest)) throw SxBackupError("SimpleX: the messages could not all be read")
                    from = "before=$oldest "
                }
            }
            val gone = HashMap<Long, JSONObject>()
            val quoting = HashMap<Long, Pair<Long, JSONObject>>()
            items { chat, item ->
                if (timed(item)) gone[sxItemID(item)] = chat
                item.optJSONObject("quotedItem")?.let { quote ->
                    val of = quote.optLong("itemId")
                    // Without a number the quoted message is gone, and may have been one whose time ran out: the text of
                    // it that the reply carries cannot be told apart, so the reply stays out too.
                    if (of > 0) quoting[sxItemID(item)] = of to chat else gone[sxItemID(item)] = chat
                }
            }
            quoting.filterValues { it.first in gone }.forEach { (id, quote) -> gone[id] = quote.second }
            for ((id, chat) in gone) sx.send("/_delete item ${ref(chat)} $id internal")
            val referred = HashSet<String>()
            // Read again: what the core says is left, not what was asked of it.
            items { _, item ->
                if (timed(item)) throw SxBackupError("SimpleX: a disappearing message could not be left out")
                item.optJSONObject("file")?.optJSONObject("fileSource")?.optString("filePath")?.let { referred += it }
            }
            sx.send("/_stop")
            val asked = JSONObject().put("archivePath", scrubbed.path).put("disableCompression", false)
                .put("parentTempDirectory", temporary.path)
            val answer = sx.send("/_db export $asked")
            if ((answer.optJSONArray("archiveErrors")?.length() ?: 0) != 0 || !scrubbed.isFile) {
                throw SxBackupError("SimpleX: the working copy could not be exported")
            }
            referred
        }.also { dir.deleteRecursively() }
    }

    private fun timed(item: JSONObject) = item.optJSONObject("meta")?.has("itemTimed") == true &&
        item.optJSONObject("meta")?.isNull("itemTimed") == false

    /** The chat of a message as a command names it. */
    private fun ref(info: JSONObject): String = when (info.optString("type")) {
        "local" -> "*" + info.getJSONObject("noteFolder").getLong("noteFolderId")
        else -> sxChatID(info) ?: throw SxBackupError("SimpleX: a chat could not be read")
    }
}
