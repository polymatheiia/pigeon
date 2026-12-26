package dev.polymatheiia.pigeon

import android.content.Context
import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Why a profile was not moved in, as the screen words it. Only a wrong passphrase leaves anything to go on with. */
enum class SxMoveFault { WRONG_PASSPHRASE, DAMAGED, NO_SPACE, NEWER, LINK, DOWNLOAD, FAILED, BACKUP_PASSPHRASE, HERE }

class SxMoveError(val fault: SxMoveFault) : Exception()

/**
 * What the file held, shown before the owner says that the old app is done with. [tor] is only of a restored backup:
 * "on" or "off" for how the old phone reached the servers, "" when the backup does not say.
 */
data class SxArrived(val name: String, val chats: Int, val others: List<String>, val missing: Int, val tor: String = "")

/**
 * A profile on its way from the old app, as its export or by the link of its "Migrate to another device", into [slot]. It is put together in `<slot>.incoming/` under a key of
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

    /** Set once the profile here came from the backup, not from the old app: it waits to be started another way. */
    private var fromBackup = false
    private var oldTor = ""

    /** The owner gave up: a download that is waited for ends. */
    @Volatile private var stopped = false

    fun stop() {
        stopped = true
    }

    /** Takes the export from [source] and has the core unpack it. [size] is its length, or -1. */
    fun read(source: InputStream, size: Long) = take { archive ->
        needs(size)
        archive.outputStream().use(source::copyTo)
    }

    /**
     * Takes what the old app uploaded and gave [link] for. A profile made only for this downloads it, as the core has
     * no other way to; it and its database go with the temporary folder. [tor] is the slot's own setting.
     */
    fun download(link: String, tor: Boolean, progress: (Long, Long) -> Unit) = take { archive ->
        val address = link.trim()
        if (LINKS.none(address::startsWith) || address.any(Char::isWhitespace)) throw SxMoveError(SxMoveFault.LINK)
        val own = File(temporary, "link")
        val files = File(own, "files")
        val scratch = File(own, "tmp")
        val wallpapers = File(own, "assets/wallpapers")
        listOf(files, scratch, wallpapers).forEach { it.mkdirs() }
        withCore(File(own, Simplex.DATABASE).path, UUID.randomUUID().toString()) { core ->
            val events = LinkedBlockingQueue<JSONObject>()
            core.listen { events.add(it) }
            val user = try {
                core.send("/u")
            } catch (e: SxError) {
                if (e.type != "noActiveUser") throw e
                val profile = JSONObject().put("displayName", "Temp").put("fullName", "")
                core.send("/_create user " + JSONObject().put("profile", profile).put("pastTimestamp", false))
            }.getJSONObject("user").getLong("userId")
            val paths = JSONObject().put("appFilesFolder", files.path).put("appTempFolder", scratch.path)
                .put("appAssetsFolder", wallpapers.parentFile!!.path)
            core.send("/set file paths $paths")
            if (tor) {
                val config = core.send("/network").getJSONObject("networkConfig")
                core.send("/_network " + config.put("socksProxy", SimplexSession.TOR).put("socksMode", "always"))
            }
            core.send("/_start main=on")
            try {
                core.send("/_download $user $address ${archive.path}")
            } catch (e: SxError) {
                throw SxMoveError(SxMoveFault.LINK)
            }
            await(events, progress)
        }
        own.deleteRecursively()
    }

    private fun await(events: LinkedBlockingQueue<JSONObject>, progress: (Long, Long) -> Unit) {
        var heard = System.nanoTime()
        while (true) {
            if (stopped || System.nanoTime() - heard > STALL_NS) throw SxMoveError(SxMoveFault.DOWNLOAD)
            val event = events.poll(200, TimeUnit.MILLISECONDS) ?: continue
            when (event.optString("type")) {
                "rcvStandaloneFileComplete" -> return
                "rcvFileError" -> throw SxMoveError(SxMoveFault.DOWNLOAD)
                "rcvFileProgressXFTP" -> {
                    heard = System.nanoTime()
                    val total = event.optLong("totalSize")
                    needs(total)
                    progress(event.optLong("receivedSize"), total)
                }
            }
        }
    }

    /**
     * Brings back the backup [scope] of [folder], which [passphrase] opens, under this phone's key. Nothing is started,
     * and [install] leaves it [SxPhase.RESTORED].
     */
    fun restore(folder: BackupFolder, passphrase: String, scope: String): SxArrived = alone {
        if (stopped) throw SxMoveError(SxMoveFault.FAILED)
        holders[slot] = this
        fromBackup = true
        orNothing {
            var theirs = ""
            var lost = 0
            var owner = ""
            val staged = File(temporary, "restored")
            unpack(restoredFiles = File(staged, "files")) { archive ->
                val got = Mobile.restoreBlobs(folder, passphrase, scope, staged.path, File(temporary, "stage").path)
                claim(got.owner, scope)
                val secret = got.secret()
                theirs = String(secret, Charsets.UTF_8)
                secret.fill(0)
                owner = got.owner
                lost = got.missing.toInt()
                oldTor = got.tor
                if (!File(staged, "archive.zip").renameTo(archive)) throw IOException("could not move the archive")
            }
            // Again, after the import: it is what goes with the profile into its account.
            SimplexBackup.identify(dir, owner, scope)
            missing += lost
            // The backup's own key does not open it: the backup is damaged, and asking again would not help.
            try {
                unlock(theirs)
            } catch (e: SxMoveError) {
                throw SxMoveError(if (e.fault == SxMoveFault.WRONG_PASSPHRASE) SxMoveFault.DAMAGED else e.fault)
            }
        }
    }

    /**
     * The same profile twice on one phone would be two copies of it running. An account that has it is one that holds it
     * or is being given it; the check and this account's own mark are one step, so of two restores at once one is refused.
     */
    private fun claim(owner: String, scope: String) = synchronized(SimplexMove) {
        val taken = Accounts.slots(NetworkKind.SIMPLEX).any {
            // Incoming first: one that is put in place between the two reads is then seen in its account.
            it != slot && (SimplexBackup.id(File(app.filesDir, it + INCOMING)) == owner || SimplexBackup.id(Accounts.dir(app, it)) == owner)
        }
        if (taken) throw SxMoveError(SxMoveFault.HERE)
        SimplexBackup.identify(dir, owner, scope)
    }

    /** Has [fill] put the export in the incoming folder, and the core unpack it. */
    private fun take(fill: (File) -> Unit) = alone {
        // Given up while another move was still at work here.
        if (stopped) throw SxMoveError(SxMoveFault.FAILED)
        holders[slot] = this
        orNothing { unpack(fill = fill) }
    }

    private fun unpack(restoredFiles: File? = null, fill: (File) -> Unit) {
        erase()
        val files = File(dir, SimplexSession.FILES)
        val assets = File(dir, "assets")
        listOf(files, temporary, File(assets, "wallpapers")).forEach { it.mkdirs() }
        val archive = File(temporary, "archive.zip")
        fill(archive)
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
        // After the import, which may make the folder anew.
        files.mkdirs()
        restoredFiles?.listFiles()?.forEach { if (!it.renameTo(File(files, it.name))) throw IOException("could not move a file") }
        tidy()
    }

    /** Opens what arrived with the passphrase of the old app and puts it under this phone's key. */
    fun unlock(passphrase: String): SxArrived = alone {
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
        orNothing { withCore(ownKey(), ::look) }.also { arrived = it }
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
    fun install(tor: Boolean) = alone {
        val what = checkNotNull(arrived) { "Nothing has arrived." }
        File(dir, "added").createNewFile()
        File(dir, "conditions").writeText("accepted")
        // What the old phone did holds too: the owner sees it, and can change it, before anything connects.
        if (tor || oldTor == "on") File(dir, "tor").createNewFile()
        // Last: from here [sweep] finishes what is begun, and the account does not start by itself.
        val words = JSONObject().put("name", what.name).put("chats", what.chats).put("others", JSONArray(what.others))
            .put("missing", what.missing)
        if (fromBackup && oldTor.isNotEmpty()) words.put("tor", oldTor)
        File(dir, if (fromBackup) RESTORED else MOVED).writeText(words.toString())
        place(app, slot)
        arrived = null
        Accounts.refresh(app)
    }

    /** Deletes what this move brought. The folder may hold a later move's by now, which stays. */
    fun discard() = alone { if (holders[slot] === this) erase() }

    /** The owner can leave a move that is at work and begin another in the same folder: that one waits here. */
    private fun <T> alone(work: () -> T): T = synchronized(lanes.getOrPut(slot) { Any() }, work)

    private fun erase() {
        arrived = null
        dir.deleteRecursively()
        keyFile.delete()
    }

    private fun ownKey() = Simplex.keyText(keyFile, File(database.path + "_chat.db"))

    private fun <T> withCore(key: String, work: (SxTransport) -> T): T = withCore(database.path, key, work)

    private fun <T> withCore(path: String, key: String, work: (SxTransport) -> T): T {
        val core = Simplex.testImport?.invoke(path, key) ?: NativeSx.open(path, key)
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
            said.startsWith(BackupWrongPassphrase) -> SxMoveFault.BACKUP_PASSPHRASE
            said.startsWith(Mobile.BackupNoBackup) || said.startsWith("damaged piece") -> SxMoveFault.DAMAGED
            FULL.any { said.contains(it, ignoreCase = true) } -> SxMoveFault.NO_SPACE
            e is ZipException -> SxMoveFault.DAMAGED
            e is SxError && e.type == "exception" -> SxMoveFault.DAMAGED
            e is IOException && space(app.filesDir) < MARGIN -> SxMoveFault.NO_SPACE
            else -> SxMoveFault.FAILED
        }
    }

    companion object {
        private const val INCOMING = ".incoming"
        private val lanes = ConcurrentHashMap<String, Any>()

        /** The move that last put something in the slot's incoming folder. */
        private val holders = ConcurrentHashMap<String, SimplexMove>()

        /** In the account's folder while the owner has not said that the old app is done with: what arrived. */
        const val MOVED = "moved"

        /** The same, for one that was brought back from the backup. */
        const val RESTORED = "restored"
        private const val MARGIN = 50L shl 20
        private const val STALL_NS = 120_000_000_000L
        private val LINKS = listOf("simplex:/file", "https://simplex.chat/file")
        private val FULL = listOf("No space left", "ENOSPC", "quota exceeded", "disk is full")

        /** What waits to be confirmed in the account folder [dir], null for nothing. */
        fun arrivedIn(dir: File): SxArrived? = marked(File(dir, MOVED))

        fun restoredIn(dir: File): SxArrived? = marked(File(dir, RESTORED))

        private fun marked(marker: File): SxArrived? {
            if (!marker.isFile) return null
            val words = runCatching { JSONObject(marker.readText()) }.getOrDefault(JSONObject())
            val others = words.optJSONArray("others") ?: JSONArray()
            return SxArrived(
                words.optString("name"), words.optInt("chats"), List(others.length(), others::getString), words.optInt("missing"),
                words.optString("tor"),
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
                if (File(dir, MOVED).isFile || File(dir, RESTORED).isFile) {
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
