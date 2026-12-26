package dev.polymatheiia.pigeon

import android.content.Context
import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private const val SCRUB_PAGE = 100
private const val STARTING_WAIT_MS = 60_000L

/** A backup of a profile that was refused, in words that name nothing. */
class SxBackupError(message: String) : Exception(message)

/**
 * A SimpleX profile in the backup folder, under the name of the account that first backed it up: the core's export of
 * its databases, which stay under the database's own key, that key sealed with the backup's, and the files the core
 * keeps encrypted. Everything that is staged is under `<slot>.backup/`, and gone when the run ends.
 */
object SimplexBackup {
    private fun work(context: Context, slot: String) = File(context.filesDir, "$slot.backup")

    /** Deletes what a run that was cut short left. */
    fun sweep(context: Context) = Accounts.slots(NetworkKind.SIMPLEX).forEach { clear(context, it) }

    fun clear(context: Context, slot: String) {
        work(context, slot).deleteRecursively()
    }

    /** Which profile this is, the same on every phone it is restored to. "" for one that was never backed up. */
    fun id(dir: File): String = File(dir, ID).takeIf { it.isFile }?.readText().orEmpty()

    fun identify(dir: File, id: String, scope: String) {
        File(dir, ID).writeText(id)
        File(dir, SCOPE).writeText(scope)
    }

    private const val ID = "backup-id"
    private const val SCOPE = "backup-scope"

    /**
     * Backs up every account that is running. One that waits for the owner, or has no profile, is left as the folder
     * has it: nothing of it is written. Returns null when all finished, else why one did not.
     */
    fun all(
        context: Context, sources: List<SimplexSource>, folder: BackupFolder, key: ByteArray, keep: Boolean,
        stopped: () -> Boolean,
    ): String? {
        var failure: String? = null
        for (source in sources) {
            if (stopped()) return Backup.STOPPED
            val session = source.session
            val end = System.currentTimeMillis() + STARTING_WAIT_MS
            while (session.state.phase == SxPhase.STARTING && System.currentTimeMillis() < end && !stopped()) Thread.sleep(100)
            val problem = when (session.state.phase) {
                SxPhase.READY -> runCatching { one(context, session, folder, key, keep, stopped) }.exceptionOrNull()?.let(::words)
                SxPhase.STARTING, SxPhase.STOPPED -> "SimpleX was not running"
                SxPhase.NEEDS_PROFILE, SxPhase.MOVED, SxPhase.RESTORED -> null
            }
            if (stopped()) return Backup.STOPPED
            failure = failure ?: problem
        }
        return failure
    }

    /** What went wrong, without what the error said, unless the words are ours: the core's may name a chat. */
    private fun words(e: Throwable): String = when {
        e is SxBackupError -> e.message.orEmpty()
        e.message?.startsWith(Mobile.BackupOtherProfile) == true ->
            "the folder already holds the SimpleX backup of another profile for this account, which was left as it is"
        else -> "SimpleX: " + e.javaClass.simpleName
    }

    private fun one(context: Context, session: SimplexSession, folder: BackupFolder, key: ByteArray, keep: Boolean, stopped: () -> Boolean) {
        val app = context.applicationContext
        val work = work(app, session.slot)
        work.deleteRecursively()
        try {
            check(work.mkdirs()) { "no room to work in" }
            val live = File(work, "live.zip")
            session.export(live, work)
            if (stopped()) return
            // The key the slot's database, and so the export, is under.
            val secret = Simplex.key(app, session.slot)
            var archive = live
            var files = File(session.dir, SimplexSession.FILES).listFiles()?.filter { it.isFile }.orEmpty()
            if (!keep) {
                archive = File(work, "scrubbed.zip")
                val referred = scrub(app, work, live, archive, secret, stopped)
                if (!live.delete()) throw SxBackupError("SimpleX: a working copy could not be deleted")
                files = files.filter { it.name in referred }
            }
            if (stopped()) return
            val profile = id(session.dir).ifEmpty { UUID.randomUUID().toString() }
            val scope = File(session.dir, SCOPE).takeIf { it.isFile }?.readText() ?: session.slot
            identify(session.dir, profile, scope)
            val set = JSONObject().put("owner", profile).put("title", session.state.name).put("disappearing", keep)
                .put("archive", archive.path)
                .put("files", JSONArray(files.map { JSONObject().put("name", it.name).put("path", it.path) }))
            val sealed = secret.toByteArray(Charsets.UTF_8)
            try {
                Mobile.backupBlobs(folder, key, scope, File(work, "stage").path, set.toString(), sealed)
            } finally {
                sealed.fill(0)
            }
        } finally {
            work.deleteRecursively()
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
                throw SxBackupError("SimpleX: with several profiles, disappearing messages cannot be left out")
            }
            val user = sx.send("/u").getJSONObject("user").getLong("userId")
            fun chats(): List<String> {
                val filters = JSONObject().put("type", "filters").put("favorite", false).put("unread", false)
                val list = sx.send("/_get chats $user pcc=on $filters").getJSONArray("chats")
                return (0 until list.length()).mapNotNull { ref(list.getJSONObject(it).getJSONObject("chatInfo")) }
            }
            fun items(chat: String, each: (JSONObject) -> Unit) {
                var before = Long.MAX_VALUE
                while (true) {
                    if (stopped()) throw SxBackupError(Backup.STOPPED)
                    val from = if (before == Long.MAX_VALUE) "" else "before=$before "
                    val page = sx.send("/_get chat $chat ${from}count=$SCRUB_PAGE").getJSONObject("chat").getJSONArray("chatItems")
                    if (page.length() == 0) return
                    val read = (0 until page.length()).map(page::getJSONObject)
                    read.forEach(each)
                    val oldest = read.minOf { sxItemID(it) }
                    if (oldest <= 0 || oldest >= before) throw SxBackupError("SimpleX: the messages could not all be read")
                    before = oldest
                }
            }
            for (chat in chats()) {
                val timed = HashSet<Long>()
                val quoting = HashMap<Long, Long>()
                items(chat) { item ->
                    if (timed(item)) timed += sxItemID(item)
                    item.optJSONObject("quotedItem")?.optLong("itemId")?.takeIf { it > 0 }?.let { quoting[sxItemID(item)] = it }
                }
                for (id in timed + quoting.filterValues { it in timed }.keys) sx.send("/_delete item $chat $id internal")
            }
            val referred = HashSet<String>()
            // Read again: what the core says is left, not what was asked of it.
            for (chat in chats()) {
                items(chat) { item ->
                    if (timed(item)) throw SxBackupError("SimpleX: a disappearing message could not be left out")
                    item.optJSONObject("file")?.optJSONObject("fileSource")?.optString("filePath")?.let { referred += it }
                }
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

    /** The chat as a command names it, null for what holds no messages. A kind that is not known stops the run. */
    private fun ref(info: JSONObject): String? = when (info.optString("type")) {
        "direct", "group" -> sxChatID(info) ?: throw SxBackupError("SimpleX: a chat could not be read")
        "local" -> "*" + info.getJSONObject("noteFolder").getLong("noteFolderId")
        "contactRequest", "contactConnection" -> null
        else -> throw SxBackupError("SimpleX: there is a kind of chat that this version cannot look through")
    }
}
