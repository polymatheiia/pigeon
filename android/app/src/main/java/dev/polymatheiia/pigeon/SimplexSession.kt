package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** [MOVED]: a profile was brought from the old app and waits for the owner to say that app is done with. */
enum class SxPhase { STARTING, NEEDS_PROFILE, MOVED, READY, STOPPED }

/** Where the account stands. [stopped] is the code of why it does not run (see [Halts]), [error] the last refusal in words. */
data class SxState(
    val phase: SxPhase,
    val stopped: String = "",
    val error: String = "",
    val name: String = "",
)

/** Stop codes, as [Halts] words them. */
const val SX_ANOTHER_CLIENT = "sx-another-client"
const val SX_NEWER = "sx-newer"
const val SX_OPEN = "sx-open"
const val SX_START = "sx-start"

/** What a link turned out to be, before anything is sent to it. */
data class SxPlan(val kind: String, val status: String, val link: String, val name: String)

/**
 * One account: its database, the core working on it, and the profile. Events and the steps of the start run in order
 * on this session's own thread; commands from a screen run on the caller's. Nothing is logged: what fails may hold
 * message text. A database that does not open stops the account and is left as it is.
 */
class SimplexSession(
    val slot: String,
    val dir: File,
    private val open: () -> SxTransport,
    private val emit: (String) -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "simplex-$slot").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArrayList<(SxState) -> Unit>()
    private val eventListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()

    @Volatile private var transport: SxTransport? = null
    @Volatile private var closed = false
    /** What the phone last said of its connection, told to the core once it runs. */
    @Volatile private var network: Pair<String, Boolean>? = null

    /** Run once when the session is closed. */
    @Volatile var closing: () -> Unit = {}

    @Volatile var userID: Long = 0
        private set

    @Volatile var state: SxState = SxState(SxPhase.STARTING)
        private set

    private val stopMarker get() = File(dir, "stopped")
    private val torMarker get() = File(dir, "tor")

    /** Written when the owner accepted the Conditions of use; says "done" once the core was told. */
    private val conditions get() = File(dir, "conditions")

    val tor: Boolean get() = torMarker.exists()

    /** What was moved in and is not confirmed yet. */
    val moved: SxArrived? get() = SimplexMove.arrivedIn(dir)

    /** The owner says that the old app is done with: from here the moved profile runs here, and only here. */
    fun confirmMove() = post {
        if (state.phase != SxPhase.MOVED) return@post
        check(File(dir, SimplexMove.MOVED).delete())
        change(SxState(SxPhase.STARTING))
        boot()
    }

    fun listen(l: (SxState) -> Unit) {
        listeners.add(l)
    }

    fun unlisten(l: (SxState) -> Unit) {
        listeners.remove(l)
    }

    /** Called with every event of the profile, in order, on the session's thread. */
    fun onEvent(l: (JSONObject) -> Unit) {
        eventListeners.add(l)
    }

    fun start() = post { boot() }

    /** Starts again after a stop: the owner said that what caused it was looked at. */
    fun startAgain() = post {
        stopMarker.delete()
        drop()
        change(SxState(SxPhase.STARTING))
        boot()
    }

    /** A barrier for tests: returns when what the session's thread was given before the call has been handled. */
    internal fun idle() {
        runCatching { worker.submit {}.get(10, TimeUnit.SECONDS) }
    }

    /** Makes the profile. The owner has accepted the Conditions of use: without that there is no call of this. */
    fun createProfile(displayName: String) = post {
        if (state.phase != SxPhase.NEEDS_PROFILE) return@post
        change(state.copy(error = ""))
        try {
            dir.mkdirs()
            if (!conditions.exists()) conditions.writeText("accepted")
            if (userID == 0L) {
                val name = displayName.trim()
                if (name.isEmpty()) throw IllegalArgumentException("Enter a name")
                val profile = JSONObject().put("displayName", name).put("fullName", "")
                userID = userOf(send("/_create user " + JSONObject().put("profile", profile).put("pastTimestamp", false)))
                run(name)
                // Sent and delivered marks; a profile that was here before keeps its own choice.
                send("/_set receipts contacts $userID on")
            } else {
                run(state.name)
            }
        } catch (e: Exception) {
            change(state.copy(error = (e as? SxError)?.message ?: e.message.orEmpty()))
        }
    }

    /** A command of the running profile. Blocks; throws [SxError]. */
    fun send(command: String): JSONObject = (transport ?: throw SxError("chatNotStarted")).send(command)

    fun transport(): SxTransport = transport ?: throw SxError("chatNotStarted")

    fun setTor(on: Boolean) {
        dir.mkdirs()
        if (on) torMarker.createNewFile() else torMarker.delete()
        if (transport != null && state.phase == SxPhase.READY) setNetwork()
    }

    /** The phone's connection changed. [type] is "wifi", "cellular", "ethernet", "other" or "none". */
    fun networkChanged(type: String, online: Boolean) {
        if (network == type to online) return
        network = type to online
        post { tellNetwork() }
    }

    /** The owner's address, "" when there is none and [create] is off. It is not answered by itself: requests wait. */
    fun address(create: Boolean): String {
        val link = try {
            send("/_show_address $userID").optJSONObject("contactLink")?.optJSONObject("connLinkContact")
        } catch (e: SxError) {
            if (e.type != "userContactLinkNotFound") throw e
            if (!create) return ""
            send("/_address $userID").optJSONObject("connLinkContact")
        }
        return linkOf(link)
    }

    /** A new link for one person. */
    fun invitation(): String = linkOf(send("/_connect $userID").optJSONObject("connLinkInvitation"))

    private fun linkOf(link: JSONObject?): String =
        link?.let { it.optString("connShortLink").ifEmpty { it.optString("connFullLink") } }.orEmpty()

    /** What [link] is. Throws if it is no SimpleX link or the core cannot read it. */
    fun plan(link: String): SxPlan {
        val text = link.trim()
        require(text.isNotEmpty() && text.none { it.isWhitespace() }) { "That is not a SimpleX link" }
        val answer = send("/_connect plan $userID $text")
        val plan = answer.getJSONObject("connectionPlan")
        val kind = plan.getString("type")
        val detail = plan.optJSONObject("${kind}Plan")
        val data = detail?.optJSONObject("contactSLinkData_") ?: detail?.optJSONObject("groupSLinkData_")
        val name = (data?.optJSONObject("profile") ?: data?.optJSONObject("groupProfile"))?.optString("displayName").orEmpty()
        val both = answer.optJSONObject("connLink")
        val full = both?.optString("connFullLink").orEmpty().ifEmpty { text }
        val short = both?.optString("connShortLink").orEmpty()
        return SxPlan(kind, detail?.optString("type").orEmpty(), if (short.isEmpty()) full else "$full $short", name)
    }

    /** Asks to connect to what [plan] answered. */
    fun connect(plan: SxPlan) {
        send("/_connect $userID ${plan.link}")
    }

    fun close() {
        if (closed) return
        closed = true
        closing()
        worker.shutdown()
        runCatching { worker.awaitTermination(5, TimeUnit.SECONDS) }
        drop()
    }

    private fun post(task: () -> Unit) {
        try {
            worker.execute {
                if (closed) return@execute
                try {
                    task()
                } catch (e: Exception) {
                    // Nothing is logged: it may hold message text.
                }
            }
        } catch (e: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun boot() {
        if (transport != null) return
        val reason = runCatching { stopMarker.takeIf { it.isFile }?.readText() }.getOrNull()
        if (reason != null) return change(SxState(SxPhase.STOPPED, reason))
        // Not even opened: nothing may run before the owner's word.
        moved?.let { return change(SxState(SxPhase.MOVED, name = it.name)) }
        try {
            dir.mkdirs()
            val opened = open()
            if (!keep(opened)) return
            opened.listen { event -> post { handle(event) } }
            val user = try {
                send("/u")
            } catch (e: SxError) {
                if (e.type != "noActiveUser") throw e
                null
            }
            val name = user?.optJSONObject("user")?.optString("localDisplayName").orEmpty()
            userID = user?.let(::userOf) ?: 0
            if (user == null || !conditions.exists()) change(SxState(SxPhase.NEEDS_PROFILE, name = name)) else run(name)
        } catch (e: Exception) {
            drop()
            val code = when {
                e is SxOpenError && e.type == "errorMigration" -> SX_NEWER
                e is SxOpenError || e is IllegalStateException -> SX_OPEN
                else -> SX_START
            }
            change(SxState(SxPhase.STOPPED, code, e.message.orEmpty()))
        }
    }

    private fun userOf(answer: JSONObject) = answer.getJSONObject("user").getLong("userId")

    /** From a profile that is there to one that is connected. */
    private fun run(name: String) {
        val files = File(dir, FILES)
        val temporary = File(dir, TEMPORARY)
        val assets = File(dir, "assets")
        listOf(files, temporary, File(assets, "wallpapers")).forEach { it.mkdirs() }
        // What was being sent when the app stopped, in the clear.
        temporary.listFiles()?.forEach { it.deleteRecursively() }
        send(
            "/set file paths " + JSONObject().put("appFilesFolder", files.path).put("appTempFolder", temporary.path)
                .put("appAssetsFolder", assets.path),
        )
        send("/_files_encrypt on")
        setNetwork()
        acceptConditions()
        send("/_start main=on")
        change(SxState(SxPhase.READY, name = name))
        tellNetwork()
    }

    /** The server operators' conditions, accepted by the owner on the setup screen, are told to the core once. */
    private fun acceptConditions() {
        if (conditions.readText() == "done") return
        val offered = send("/_operators").getJSONObject("conditions")
        val id = offered.getJSONObject("currentConditions").getLong("conditionsId")
        val operators = offered.optJSONArray("serverOperators") ?: JSONArray()
        val enabled = (0 until operators.length()).map(operators::getJSONObject).filter { it.optBoolean("enabled") }
            .map { it.getLong("operatorId") }
        if (enabled.isNotEmpty()) send("/_accept_conditions $id ${enabled.joinToString(",")}")
        conditions.writeText("done")
    }

    /** The core's own settings, with only the proxy changed: what it sets for private routing stays. */
    private fun setNetwork() {
        val config = send("/network").getJSONObject("networkConfig")
        if (tor) config.put("socksProxy", TOR).put("socksMode", "always") else config.remove("socksProxy")
        send("/_network $config")
    }

    private fun tellNetwork() {
        val (type, online) = network ?: return
        if (state.phase != SxPhase.READY) return
        send("/_network info " + JSONObject().put("networkType", type).put("online", online))
    }

    private fun handle(event: JSONObject) {
        // Another profile in the same database (one that was moved in) is not shown.
        val user = event.optJSONObject("user")
        if (user != null && userID != 0L && user.optLong("userId") != userID) return
        // The same profile runs elsewhere, and took the queues: nothing that happens here would hold.
        if (event.optString("type") == "contactAnotherClient") return stop(SX_ANOTHER_CLIENT)
        for (l in eventListeners) runCatching { l(event) }
    }

    private fun stop(code: String) {
        runCatching { stopMarker.writeText(code) }
        runCatching { send("/_stop") }
        drop()
        change(SxState(SxPhase.STOPPED, code, name = state.name))
    }

    /**
     * Takes the core that was just opened. Opening can outlast the wait of [close], which has set [closed] before it
     * drops: one that comes after that is closed here.
     */
    @Synchronized
    private fun keep(opened: SxTransport): Boolean {
        if (closed) {
            runCatching { opened.close() }
            return false
        }
        transport = opened
        return true
    }

    @Synchronized
    private fun drop() {
        val open = transport ?: return
        transport = null
        runCatching { open.close() }
    }

    private fun change(next: SxState) {
        if (next == state) return
        val before = state
        state = next
        for (l in listeners) runCatching { l(next) }
        if (next.stopped != before.stopped || next.phase != before.phase) {
            val event = JSONObject().put("type", "state").put("network", slot).put("chatID", "").put("messageID", "")
                .put("notify", false).put("status", next.phase.name.lowercase())
            runCatching { emit(event.toString()) }
        }
    }

    companion object {
        const val FILES = "files"
        const val TEMPORARY = "tmp"
        /** This phone's own port, which the core takes written without a host, and refuses as "localhost". */
        const val TOR = ":9050"
    }
}
