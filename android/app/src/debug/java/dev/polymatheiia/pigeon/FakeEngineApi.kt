package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An engine with scripted contents, for tests. Debug builds only. */
class FakeEngineApi : EngineApi {
    var listener: (String) -> Unit = {}

    /** What the engine tags its events with. Messenger's names none. */
    var network = ""

    /** The phone number the account is linked as, "+digits", or "". */
    var accountName = ""

    /** How often the engine was asked for it. */
    var accountNameCalls = 0

    var haltedCode = ""
    var isLoggedIn = true
    var hasHistory = true
    var sendFailure: String? = null

    /** When set, the engine calls that wait for the network ([send], [sendScheduledNow], [dueReminders]) wait for this first. */
    @Volatile var hang: java.util.concurrent.CountDownLatch? = null
    var reconnectable = false
    var waitingUntil = 0L
    var reconnects = 0
        private set
    val accepted = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    val markedRead = mutableListOf<String>()
    val sent = mutableListOf<String>()
    var olderRequests = 0
        private set
    var chatReads = 0
        private set

    /** What a sendFile call was given. */
    data class SentFile(
        val chatID: String,
        val path: String,
        val kind: String,
        val mime: String,
        val name: String,
        val width: Long,
        val height: Long,
        val durationMS: Long,
    )

    val sentFiles = mutableListOf<SentFile>()
    val retried = mutableListOf<String>()
    val fetched = mutableListOf<String>()
    val cancelled = mutableListOf<String>()
    val touched = mutableListOf<String>()
    val searched = mutableListOf<String>()
    val started = mutableListOf<String>()
    val groups = mutableListOf<Pair<String, String>>()

    /** Makes fetch, retry, search, startChat or createGroup fail with this message. */
    var fetchFailure: String? = null
    var retryFailure: String? = null
    var searchFailure: String? = null
    var startFailure: String? = null
    var groupFailure: String? = null

    /** While set, a fetch waits for it to open, or for a cancel of its message. */
    var fetchGate: CountDownLatch? = null

    /** While set, a sendFile waits for it to open. */
    var sendGate: CountDownLatch? = null

    /** What fetch reports to the listener, as done to total, before it ends. */
    var fetchProgress = listOf<Pair<Long, Long>>()

    /** Who a search finds. */
    var people = listOf<Person>()

    /** When set, a search finds exactly these, whatever it asks for. */
    var found: List<Person>? = null

    /** While set, a search or a createGroup waits for it to open. */
    var searchGate: CountDownLatch? = null
    var groupGate: CountDownLatch? = null

    private var files = 0

    private class Entry(
        val name: String,
        var unread: Boolean,
        val muted: Boolean,
        var request: Boolean,
        val isGroup: Boolean,
        val encrypted: Boolean,
    )

    private val chats = linkedMapOf<String, Entry>()
    private val stored = linkedMapOf<String, MutableList<JSONObject>>()

    @Synchronized
    fun addChat(
        chatID: String,
        name: String,
        unread: Boolean = false,
        muted: Boolean = false,
        request: Boolean = false,
        isGroup: Boolean = false,
        encrypted: Boolean = false,
    ) {
        chats[chatID] = Entry(name, unread, muted, request, isGroup, encrypted)
        stored.getOrPut(chatID) { mutableListOf() }
    }

    @Synchronized
    fun add(
        chatID: String,
        id: String,
        body: String,
        timestampMS: Long,
        fromMe: Boolean = false,
        status: String = "",
        media: Media? = null,
        call: CallEntry? = null,
        notice: String = "",
    ) {
        val message = JSONObject()
            .put("id", id).put("chatID", chatID).put("senderID", if (fromMe) "me" else "bob")
            .put("senderName", if (fromMe) "" else "Bob").put("body", body).put("status", status)
            .put("timestampMS", timestampMS).put("fromMe", fromMe)
        if (notice != "") message.put("notice", notice).put("senderID", "").put("senderName", "")
        media?.let {
            message.put(
                "media",
                JSONObject().put("kind", it.kind.name.lowercase()).put("name", it.name).put("mime", it.mime)
                    .put("size", it.size).put("path", it.path).put("width", it.width).put("height", it.height)
                    .put("durationMS", it.durationMS),
            )
        }
        call?.let {
            // As the engine writes it: only what is set.
            val marks = JSONObject()
            if (it.video) marks.put("video", true)
            if (it.state == CallState.MISSED) marks.put("missed", true)
            if (it.state == CallState.ONGOING) marks.put("incoming", true)
            if (it.durationMS > 0) marks.put("durationMS", it.durationMS)
            message.put("call", marks)
        }
        stored.getValue(chatID).add(message)
        // The engine's order: time, then ID.
        stored.getValue(chatID).sortWith(compareBy<JSONObject> { it.getLong("timestampMS") }.thenBy { it.getString("id") })
    }

    /** A message arriving while the app runs. */
    fun deliver(chatID: String, id: String, body: String, timestampMS: Long, notify: Boolean = true) {
        synchronized(this) {
            add(chatID, id, body, timestampMS)
            chats[chatID]?.unread = true
        }
        emit("message", chatID, id, notify)
    }

    fun edit(chatID: String, id: String, body: String) {
        synchronized(this) { stored.getValue(chatID).single { it.getString("id") == id }.put("body", body) }
        emit("message", chatID, id)
    }

    fun unsend(chatID: String, id: String) {
        synchronized(this) { stored.getValue(chatID).removeAll { it.getString("id") == id } }
        emit("message", chatID, id)
    }

    // Message actions.

    val reacted = mutableListOf<Pair<String, String>>()
    val unreacted = mutableListOf<Pair<String, String>>()
    val replied = mutableListOf<Pair<String, String>>()
    val edited = mutableListOf<Pair<String, String>>()
    val unsentIDs = mutableListOf<String>()

    /** Makes the next actions fail with this message. */
    var actionFailure: String? = null

    /** While set, an action waits for it to open: the screen shows it pending meanwhile. */
    var actionGate: CountDownLatch? = null

    /** What a message allows, where a test says so; otherwise what Messenger would: see [allowedFor]. */
    private val allowances = mutableMapOf<String, JSONObject>()

    @Synchronized
    fun allow(id: String, react: Boolean = true, reply: Boolean = true, edit: Boolean = false, unsend: Boolean = false, emoji: List<String> = emptyList()) {
        allowances[id] = JSONObject().put("react", react).put("reply", reply).put("edit", edit).put("unsend", unsend)
            .put("emoji", JSONArray(emoji))
    }

    private fun allowedFor(message: JSONObject): JSONObject = allowances[message.getString("id")] ?: run {
        val own = message.getBoolean("fromMe")
        val gone = message.optBoolean("unsent") || (own && message.getString("status") != "sent")
        JSONObject().put("react", !gone).put("reply", !gone).put("edit", own && !gone && !message.has("media"))
            .put("unsend", own && !gone)
            .put("decline", !own && message.optJSONObject("call")?.optBoolean("incoming") == true)
    }

    private fun act(what: String) {
        checkNotHalted()
        actionGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "the action was never released" } }
        actionFailure?.let { error(it) }
    }

    private fun find(messageID: String): Pair<String, JSONObject> = synchronized(this) {
        val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.getString("id") == messageID } }
        chatID to list.first { it.getString("id") == messageID }
    }

    private fun setReaction(message: JSONObject, emoji: String, name: String, mine: Boolean, add: Boolean) {
        val all = message.optJSONArray("reactions") ?: JSONArray()
        val kept = (0 until all.length()).map { all.getJSONObject(it) }.toMutableList()
        if (mine) kept.removeAll { it.getBoolean("mine") }
        val existing = kept.firstOrNull { it.getString("emoji") == emoji }
        if (add) {
            if (existing != null) {
                existing.put("count", existing.getInt("count") + 1).put("mine", existing.getBoolean("mine") || mine)
            } else {
                kept.add(JSONObject().put("emoji", emoji).put("count", 1).put("mine", mine).put("names", JSONArray(listOfNotNull(name.ifEmpty { null }))))
            }
        } else {
            kept.removeAll { it.getString("emoji") == emoji }
        }
        message.put("reactions", JSONArray(kept))
    }

    override fun react(messageID: String, emoji: String) {
        act("react")
        val (chatID, message) = find(messageID)
        synchronized(this) {
            reacted.add(messageID to emoji)
            setReaction(message, emoji, "", mine = true, add = true)
        }
        emit("reaction", chatID, messageID)
    }

    override fun unreact(messageID: String, emoji: String) {
        act("unreact")
        val (chatID, message) = find(messageID)
        synchronized(this) {
            unreacted.add(messageID to emoji)
            setReaction(message, emoji, "", mine = true, add = false)
        }
        emit("reaction", chatID, messageID)
    }

    /** Someone else reacting, as the engine reports it. */
    fun deliverReaction(chatID: String, messageID: String, emoji: String, name: String = "Bob", notify: Boolean = true) {
        synchronized(this) { setReaction(find(messageID).second, emoji, name, mine = false, add = true) }
        emit("reaction", chatID, messageID, notify, emoji = emoji, name = name)
    }

    /** Someone taking their reaction back. */
    fun removeReaction(chatID: String, messageID: String, emoji: String) {
        synchronized(this) { setReaction(find(messageID).second, emoji, "", mine = false, add = false) }
        emit("reaction", chatID, messageID)
    }

    override fun reply(messageID: String, text: String): String {
        act("reply")
        val (chatID, original) = find(messageID)
        val id = synchronized(this) {
            replied.add(messageID to text)
            val id = "reply-${replied.size}"
            add(chatID, id, text, System.currentTimeMillis(), fromMe = true, status = "sent")
            stored.getValue(chatID).first { it.getString("id") == id }.put(
                "replyTo",
                JSONObject().put("messageID", messageID).put("senderName", original.getString("senderName")).put("body", original.getString("body")),
            )
            id
        }
        emit("message", chatID, id)
        return id
    }

    override fun edit(messageID: String, text: String) {
        act("edit")
        val (chatID, message) = find(messageID)
        synchronized(this) {
            edited.add(messageID to text)
            message.put("body", text).put("edited", true)
        }
        emit("message", chatID, messageID)
    }

    /** The calls that were turned down, by message; and what makes the next one fail. */
    val declined = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var declineFailure: String? = null

    override fun declineCall(messageID: String) {
        declineFailure?.let { error(it) }
        val (chatID, message) = find(messageID)
        synchronized(this) {
            declined.add(messageID)
            message.put("call", JSONObject().put("declined", true))
        }
        emit("message", chatID, messageID)
    }

    override fun unsend(messageID: String) {
        act("unsend")
        val (chatID, message) = find(messageID)
        synchronized(this) {
            unsentIDs.add(messageID)
            message.put("body", "").put("unsent", true).remove("reactions")
        }
        emit("message", chatID, messageID)
    }

    /** The network's answer to a send. */
    fun sendStatus(chatID: String, messageID: String) = emit("send_status", chatID, messageID)

    /** A download's progress, as the engine reports it while a file comes in. */
    fun progress(messageID: String, status: String = "1/10") = emit("progress", "", messageID, status = status)

    fun readElsewhere(chatID: String) {
        synchronized(this) { chats[chatID]?.unread = false }
        emit("read", chatID)
    }

    /** A chat deleted somewhere else. */
    fun remove(chatID: String) {
        synchronized(this) {
            chats.remove(chatID)
            stored.remove(chatID)
        }
        emit("chat", chatID)
    }

    /** The engine says that its state changed, with no new warning. */
    fun stateChanged() = emit("state", "")

    /** A warning that comes while logging in again ends that login. */
    fun halt(code: String) {
        haltedCode = code
        loggingInAgain = false
        emit("state", "")
    }

    private fun emit(
        type: String,
        chatID: String,
        messageID: String = "",
        notify: Boolean = false,
        status: String = "",
        emoji: String = "",
        name: String = "",
    ) = listener(
        JSONObject().put("type", type).put("chatID", chatID)
            .put("messageID", messageID).put("notify", notify).put("status", status)
            .put("emoji", emoji).put("name", name)
            .apply { if (network.isNotEmpty()) put("network", network) }.toString(),
    )

    private fun checkNotHalted() {
        check(haltedCode == "") { "stopped after an account warning" }
    }

    /** What the login calls return, in order. */
    val loginSteps = ArrayDeque<() -> String>()
    var loginsStarted = 0
        private set
    val loginAnswers = java.util.concurrent.CopyOnWriteArrayList<String>()
    var loginFlow = ""
    var loginAgent = ""

    private fun nextStep(): String = synchronized(loginSteps) { loginSteps.removeFirst() }()

    override fun startLogin(flowID: String): String {
        loginFlow = flowID
        loginsStarted++
        return nextStep()
    }

    /** The confirmations that logins after a stop came with. */
    val loginConfirmations = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var loggingInAgain = false

    /** As the engine does: without a stop it is a plain login, and only a stop about the login lets one start. */
    override fun logInAgain(confirm: String, flowID: String): String {
        require(confirm == CHECKED_ACCOUNT) { "logging in again needs the confirmation" }
        if (haltedCode == "") {
            check(!isLoggedIn) { "already logged in" }
        } else if (!loggingInAgain) {
            check(!reconnectable()) { "stopped, tap Reconnect" }
            check(Mobile.logInAgainNeeds(haltedCode) != "") { "stopped after an account warning" }
        }
        loginConfirmations.add(confirm)
        loggingInAgain = haltedCode != ""
        return startLogin(flowID)
    }

    private fun loggedInAgain() {
        if (loggingInAgain) haltedCode = ""
        loggingInAgain = false
    }

    private fun stepType(step: String) = runCatching { JSONObject(step).optString("type") }.getOrDefault("")

    /** As the engine does, cookies that are taken end the stop that the login was for. */
    override fun submitCookies(payload: String, userAgent: String): String {
        loginAnswers.add(payload)
        loginAgent = userAgent
        return nextStep().also { if (stepType(it) != "cookies") loggedInAgain() }
    }

    /** While set, a submitInput waits for it to open. */
    var inputGate: CountDownLatch? = null

    /** Makes submitInput fail with this message, after it was counted. */
    var inputFailure: String? = null

    override fun submitInput(payload: String): String {
        loginAnswers.add(payload)
        inputGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "the answer was never released" } }
        inputFailure?.let { error(it) }
        return nextStep()
    }

    /** How many times waitLogin was called, and what it does: by default it returns the next scripted step. */
    var loginWaits = 0
        private set
    var whileWaiting: () -> Unit = {}

    override fun waitLogin(): String {
        synchronized(this) { loginWaits++ }
        whileWaiting()
        return nextStep().also { if (stepType(it) == "complete") loggedInAgain() }
    }

    /** Given up logins, and what the engine does about the wait that runs. */
    @Volatile var loginCancels = 0
        private set
    var whenCancelled: () -> Unit = {}

    override fun cancelLogin() {
        loginCancels++
        whenCancelled()
    }

    /** As Signal's engine says how the history from the phone goes. */
    @Volatile var history = ""
    @Volatile var historyRetries = 0
        private set

    override fun historyState() = history

    override fun retryHistory() {
        historyRetries++
        historyChanged("pending")
    }

    fun historyChanged(state: String) {
        history = state
        emit("history", "", status = state)
    }

    override fun accountName(): String { accountNameCalls++; return accountName }

    override fun loggedIn() = isLoggedIn
    override fun historySetUp(): Boolean {
        checkNotHalted()
        return hasHistory
    }

    @Synchronized
    override fun chats(): String = JSONArray(
        chats.also { chatReads++ }.map { (id, chat) ->
            val last = stored.getValue(id).lastOrNull()
            JSONObject()
                .put("id", id).put("name", chat.name).put("preview", last?.getString("body") ?: "")
                .put("lastActivityMS", last?.getLong("timestampMS") ?: 0).put("isGroup", chat.isGroup)
                .put("unread", chat.unread).put("muted", chat.muted).put("request", chat.request).put("encrypted", chat.encrypted)
        },
    ).toString()

    /** The most messages one read gives: two here, fifty in the engine. */
    @Volatile var pageSize = 2

    /** Pages of two, like the engine's pages of fifty. */
    @Synchronized
    override fun messages(chatID: String, beforeMS: Long, beforeID: String): String = JSONArray(
        stored[chatID].orEmpty()
            .filter {
                beforeMS <= 0 || it.getLong("timestampMS") < beforeMS ||
                    (it.getLong("timestampMS") == beforeMS && beforeID.isNotEmpty() && it.getString("id") < beforeID)
            }
            .takeLast(pageSize)
            .map { JSONObject(it.toString()).put("actions", allowedFor(it)) },
    ).toString()

    override fun send(chatID: String, text: String): String {
        hang?.await(30, java.util.concurrent.TimeUnit.SECONDS)
        checkNotHalted()
        sendFailure?.let { error(it) }
        val id = synchronized(this) {
            sent.add(text)
            val id = "sent-${sent.size}"
            add(chatID, id, text, System.currentTimeMillis(), fromMe = true, status = "sent")
            id
        }
        emit("message", chatID)
        return id
    }

    override fun sendFile(
        chatID: String,
        path: String,
        kind: String,
        mime: String,
        name: String,
        width: Long,
        height: Long,
        durationMS: Long,
    ): String {
        checkNotHalted()
        synchronized(this) { sentFiles.add(SentFile(chatID, path, kind, mime, name, width, height, durationMS)) }
        sendGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "the upload was never released" } }
        sendFailure?.let { error(it) }
        val id = synchronized(this) {
            val id = "file-${++files}"
            val media = Media(
                MediaKind.valueOf(kind.uppercase()), name, mime, File(path).length(), path,
                width.toInt(), height.toInt(), durationMS,
            )
            add(chatID, id, name, System.currentTimeMillis(), fromMe = true, status = "sent", media = media)
            id
        }
        emit("message", chatID, id)
        return id
    }

    override fun retry(messageID: String): String {
        checkNotHalted()
        synchronized(this) { retried.add(messageID) }
        retryFailure?.let { error(it) }
        val (chatID, id) = synchronized(this) {
            val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.getString("id") == messageID } }
            val failed = list.first { it.getString("id") == messageID }
            val id = "retry-${retried.size}"
            list[list.indexOf(failed)] = JSONObject(failed.toString()).put("id", id).put("status", "sent")
            chatID to id
        }
        emit("message", chatID, messageID)
        return id
    }

    override fun fetch(messageID: String): String {
        checkNotHalted()
        synchronized(this) {
            fetched.add(messageID)
            cancelled.remove(messageID)
        }
        fetchProgress.forEach { (done, total) -> emit("progress", "", messageID, status = "$done/$total") }
        fetchGate?.let { gate ->
            while (!gate.await(10, TimeUnit.MILLISECONDS)) {
                check(synchronized(this) { messageID !in cancelled }) { "cancelled" }
            }
        }
        fetchFailure?.let { error(it) }
        val (chatID, path) = synchronized(this) {
            val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.getString("id") == messageID } }
            val media = list.first { it.getString("id") == messageID }.getJSONObject("media")
            if (media.getString("path").isEmpty()) media.put("path", "/fake/media/$messageID")
            chatID to media.getString("path")
        }
        emit("message", chatID, messageID)
        return path
    }

    @Synchronized
    override fun touch(messageIDs: String) {
        val ids = org.json.JSONArray(messageIDs)
        for (i in 0 until ids.length()) touched.add(ids.getString(i))
    }

    @Synchronized
    override fun cancel(messageID: String) {
        cancelled.add(messageID)
    }

    override fun search(query: String): String {
        checkNotHalted()
        synchronized(this) { searched.add(query) }
        searchGate?.let { check(it.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "the search was never released" } }
        searchFailure?.let { error(it) }
        val found = this.found ?: people.filter { query.isNotBlank() && it.name.contains(query.trim(), ignoreCase = true) }
        return JSONArray(found.map { JSONObject().put("id", it.id).put("name", it.name) }).toString()
    }

    override fun startChat(personID: String): String {
        checkNotHalted()
        synchronized(this) { started.add(personID) }
        startFailure?.let { error(it) }
        return synchronized(this) {
            val name = people.firstOrNull { it.id == personID }?.name ?: personID
            addChat("chat-$personID", name)
            "chat-$personID"
        }
    }

    override fun createGroup(name: String, personIDs: String): String {
        checkNotHalted()
        synchronized(this) { groups.add(name to personIDs) }
        groupGate?.let { check(it.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "the group was never released" } }
        groupFailure?.let { error(it) }
        return synchronized(this) {
            addChat("group-${groups.size}", name, isGroup = true)
            "group-${groups.size}"
        }
    }

    override fun markRead(chatID: String) {
        val changed = synchronized(this) {
            val chat = chats[chatID]
            val was = chat?.unread == true
            chat?.unread = false
            was
        }
        if (changed) emit("read", chatID)
        checkNotHalted()
        // The engine says so for a chat it does not have.
        check(synchronized(this) { chatID in chats }) { "unknown chat" }
        synchronized(this) { markedRead.add(chatID) }
    }

    @Synchronized
    override fun acceptRequest(chatID: String) {
        checkNotHalted()
        accepted.add(chatID)
        chats[chatID]?.request = false
        // The engine says so, as it does when a request is accepted.
        emit("chat", chatID)
    }

    @Synchronized
    override fun deleteRequest(chatID: String) {
        checkNotHalted()
        deleted.add(chatID)
        chats.remove(chatID)
        stored.remove(chatID)
        emit("chat", chatID)
    }

    override fun reconnectable() = reconnectable

    override fun reconnect() {
        reconnects++
    }

    /** The confirmations that starts after a recorded stop came with. */
    val resumeConfirmations = java.util.concurrent.CopyOnWriteArrayList<String>()

    override fun resume(confirm: String) {
        require(confirm == CHECKED_ACCOUNT) { "resume needs the confirmation" }
        resumeConfirmations.add(confirm)
        if (haltedCode == "") return
        reconnectable = false
        halt("")
    }

    val logOuts = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** What the network says to a log out, and what the engine fails with instead of doing it. */
    @Volatile var logOutEnds = true
    @Volatile var logOutError: String? = null

    /** The chats go with what was organised for them, and a stopped account is not asked to end the session. */
    override fun logOut(confirm: String): Boolean {
        require(confirm == LOG_OUT) { "logging out needs the confirmation" }
        val ended = synchronized(this) {
            logOutError?.let { error(it) }
            logOuts.add(confirm)
            val ended = logOutEnds && haltedCode == "" && isLoggedIn
            val own = network.ifEmpty { "messenger" }
            chats.clear()
            stored.clear()
            pinned.removeAll { it.first == own }
            snoozes.keys.removeAll { it.first == own }
            scheduledRows.removeAll { it.getString("network") == own }
            persons.keys.removeAll { it.network == own }
            personPictures.values.removeAll { it.network == own }
            dismissed.removeAll { pair -> pair.any { it.network == own } }
            isLoggedIn = false
            haltedCode = ""
            reconnectable = false
            loggingInAgain = false
            waitingUntil = 0
            ended
        }
        emit("state", "", status = "logged-out")
        return ended
    }

    override fun waitingUntil() = waitingUntil

    @Synchronized
    override fun loadOlder(chatID: String): Boolean {
        checkNotHalted()
        olderRequests++
        historyEnded += chatID
        return true
    }

    /** The chats whose whole history is known to be stored. */
    val historyEnded: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    override fun nothingOlder(chatID: String) = chatID in historyEnded

    override fun halted() = haltedCode

    /** What the backup calls were given: "setup:<passphrase length>", "run:<scope>", "restore:<scope>:<confirm>". */
    val backupCalls = mutableListOf<String>()
    var backupKeyBytes = ByteArray(32) { (it + 1).toByte() }
    var backupFailure: String? = null

    /** Makes a restore without confirm fail as an engine with chats does. */
    var chatsPresent = false
    /** Holds a restore until the test opens it, so that the screen can be turned or closed while the engine works. */
    @Volatile var restoreGate: java.util.concurrent.CountDownLatch? = null
    var restoreResult = """{"chats":1,"messages":2,"files":0,"missing":[],"damaged":[],"extra":{}}"""

    override fun backupSetup(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, passphrase: String): ByteArray {
        backupCalls += "setup:${passphrase.length}"
        backupFailure?.let { throw IllegalStateException(it) }
        return backupKeyBytes.clone()
    }

    /** What the last run was told about messages that disappear. */
    @Volatile var backupDisappearing: Boolean? = null

    override fun setBackupDisappearing(keep: Boolean) {
        backupDisappearing = keep
    }

    override fun backupRun(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, extra: String, scope: String): String {
        backupCalls += "run:$scope"
        backupFailure?.let { throw IllegalStateException(it) }
        return """{"written":1,"deleted":0,"doneMS":1}"""
    }

    override fun backupRestore(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, passphrase: String, scope: String, confirm: Boolean): String {
        backupCalls += "restore:$scope:$confirm"
        restoreGate?.let { check(it.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "the restore was never released" } }
        backupFailure?.let { throw IllegalStateException(it) }
        if (chatsPresent && !confirm) throw IllegalStateException(BackupNeedsConfirm)
        return restoreResult
    }

    override fun backupRestoreWithKey(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, scope: String, confirm: Boolean): String {
        backupCalls += "restoreKey:$scope:$confirm"
        backupFailure?.let { throw IllegalStateException(it) }
        return restoreResult
    }

    // Search, pin, snooze and scheduled messages

    /** What the engine's clock says, for snoozes and scheduled sends. */
    @Volatile var nowMS = System.currentTimeMillis()

    /** What a search finds, as the engine would: chats by name, messages by text. */
    var searchHits = listOf<SearchHit>()
    var searchAllFailure: String? = null
    val searchedAll = mutableListOf<String>()
    val pinned = linkedSetOf<Pair<String, String>>()

    class Snoozed(var untilMS: Long, var woken: Boolean = false, var reminded: Boolean = false)

    val snoozes = linkedMapOf<Pair<String, String>, Snoozed>()
    var organiseFailure: String? = null

    /** What the engine's search does to text and terms: case and accents do not matter. */
    private fun fold(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase()

    /** Every term begins a word of the text. */
    private fun matches(terms: List<String>, text: String) = (" " + fold(text)).let { folded -> terms.all { folded.contains(" $it") } }

    /** Chats by name and messages by text: what the engine finds in what it stores. Requests are not searched. */
    private fun storedHits(terms: List<String>): List<SearchHit> {
        val found = mutableListOf<SearchHit>()
        for ((id, chat) in chats) {
            if (chat.request) continue
            val list = stored.getValue(id)
            val last = list.lastOrNull()
            if (matches(terms, chat.name)) {
                found += SearchHit(ChatKey(network.ifEmpty { "messenger" }, id), chat.name, chat.isGroup, "", last?.getString("body") ?: "", last?.getLong("timestampMS") ?: 0, false)
            }
            for (m in list) {
                val text = m.getString("body").ifEmpty { m.optJSONObject("media")?.optString("name") ?: "" }
                val file = m.optJSONObject("media")?.optString("name") ?: ""
                if (matches(terms, m.getString("body") + " " + file)) {
                    found += SearchHit(ChatKey(network.ifEmpty { "messenger" }, id), chat.name, chat.isGroup, m.getString("id"), text, m.getLong("timestampMS"), m.getBoolean("fromMe"))
                }
            }
        }
        return found
    }

    @Synchronized
    override fun searchAll(query: String): String {
        searchedAll.add(query)
        searchAllFailure?.let { error(it) }
        val terms = fold(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return "[]"
        // Scripted hits are for chats a test does not seed.
        val scripted = searchHits.filter { hit -> matches(terms, hit.chatName) || matches(terms, hit.text) }
        val all = (storedHits(terms) + scripted).distinctBy { it.key to it.messageID }
        return JSONArray(
            all.sortedWith(compareByDescending<SearchHit> { it.timestampMS }.thenBy { !it.isChat }).map {
                    JSONObject().put("kind", if (it.isChat) "chat" else "message").put("chatID", it.key.id)
                        .put("chatName", it.chatName).put("isGroup", it.isGroup).put("messageID", it.messageID)
                        .put("text", it.text).put("timestampMS", it.timestampMS).put("fromMe", it.fromMe)
                },
        ).toString()
    }

    @Synchronized
    override fun pin(network: String, chatID: String, pinned: Boolean) {
        organiseFailure?.let { error(it) }
        if (pinned) this.pinned.add(network to chatID) else this.pinned.remove(network to chatID)
        emit("organise", chatID)
    }

    @Synchronized
    override fun snooze(network: String, chatID: String, untilMS: Long) {
        organiseFailure?.let { error(it) }
        check(untilMS > nowMS) { "that time has already passed" }
        snoozes[network to chatID] = Snoozed(untilMS)
        emit("organise", chatID)
    }

    @Synchronized
    override fun unsnooze(network: String, chatID: String) {
        organiseFailure?.let { error(it) }
        snoozes.remove(network to chatID)
        emit("organise", chatID)
    }

    @Synchronized
    override fun organiseState(): String {
        organiseFailure?.let { error(it) }
        return JSONObject()
            .put("pinned", JSONArray(pinned.map { JSONObject().put("network", it.first).put("chatID", it.second) }))
            .put(
                "snoozed",
                JSONArray(
                    snoozes.map { (key, s) ->
                        JSONObject().put("network", key.first).put("chatID", key.second).put("untilMS", s.untilMS).put("woken", s.woken)
                    },
                ),
            ).toString()
    }

    @Synchronized
    override fun dueReminders(): String {
        hang?.await(30, java.util.concurrent.TimeUnit.SECONDS)
        snoozes.values.filter { !it.woken && it.untilMS <= nowMS }.forEach { it.woken = true }
        return JSONArray(
            snoozes.filterValues { it.woken && !it.reminded }.keys
                .map { JSONObject().put("network", it.first).put("chatID", it.second) },
        ).toString()
    }

    @Synchronized
    override fun reminded(network: String, chatID: String) {
        snoozes[network to chatID]?.reminded = true
    }

    @Synchronized
    override fun nextDueMS(): Long = (snoozes.values.filter { !it.woken }.map { it.untilMS } +
        scheduledRows.filter { it.getString("state") == "scheduled" }.map { it.getLong("sendAtMS") }).minOrNull() ?: 0

    /** The engine's scheduled messages. A test may script the state of one. */
    val scheduledRows = mutableListOf<JSONObject>()
    var scheduleFailure: String? = null
    val scheduledSent = mutableListOf<String>()
    var runDueCalls = 0
        private set
    private var scheduledIDs = 0

    @Synchronized
    override fun schedule(chatID: String, text: String, atMS: Long): String {
        scheduleFailure?.let { error(it) }
        // The engine's rules: something to send, a time to come, and a chat that takes it.
        check(text.isNotBlank()) { "there is nothing to send" }
        check(atMS > nowMS) { "that time has already passed" }
        val chat = chats[chatID] ?: error("unknown chat")
        check(!chat.request) { "a message request cannot be scheduled" }
        val row = JSONObject().put("id", "s${++scheduledIDs}").put("network", network.ifEmpty { "messenger" })
            .put("chatID", chatID).put("body", text).put("sendAtMS", atMS).put("state", "scheduled").put("detail", "")
            .put("notified", false)
        scheduledRows.add(row)
        emit("scheduled", chatID)
        return row.toString()
    }

    @Synchronized
    override fun scheduledMessages(): String = JSONArray(scheduledRows.sortedBy { it.getLong("sendAtMS") }).toString()

    @Synchronized
    private fun row(id: String) = scheduledRows.first { it.getString("id") == id }

    @Synchronized
    override fun editScheduled(id: String, text: String) {
        check(text.isNotBlank()) { "there is nothing to send" }
        row(id).put("body", text)
        emit("scheduled", "")
    }

    @Synchronized
    override fun moveScheduled(id: String, atMS: Long) {
        check(atMS > nowMS) { "that time has already passed" }
        row(id).put("sendAtMS", atMS).put("state", "scheduled").put("detail", "").put("notified", false)
        emit("scheduled", "")
    }

    @Synchronized
    override fun cancelScheduled(id: String) {
        scheduledRows.remove(row(id))
        emit("scheduled", "")
    }

    /** When set, sending a scheduled message now fails with this. */
    @Volatile var sendNowError: String? = null


    override fun sendScheduledNow(id: String): String {
        hang?.await(30, java.util.concurrent.TimeUnit.SECONDS)
        return sendNow(id)
    }

    @Synchronized
    private fun sendNow(id: String): String {
        sendNowError?.let { error(it) }
        val row = row(id)
        val messageID = deliverScheduled(row)
        emit("scheduled", row.getString("chatID"))
        return messageID
    }

    /** Sends a scheduled message to its chat as any send, and forgets it; a chat that is gone fails it. */
    private fun deliverScheduled(row: JSONObject): String {
        val chatID = row.getString("chatID")
        if (chatID !in chats) {
            row.put("state", "failed").put("detail", "unknown chat")
            error("unknown chat")
        }
        scheduledRows.remove(row)
        scheduledSent.add(row.getString("body"))
        sent.add(row.getString("body"))
        val id = "sent-${sent.size}"
        add(chatID, id, row.getString("body"), System.currentTimeMillis(), fromMe = true, status = "sent")
        emit("message", chatID)
        return id
    }

    /** Sends the ones due, and only those still waiting for their time. */
    @Synchronized
    override fun runDue() {
        runDueCalls++
        for (row in scheduledRows.filter { it.getString("state") == "scheduled" && it.getLong("sendAtMS") <= nowMS }) {
            runCatching { deliverScheduled(row) }
        }
    }

    @Synchronized
    override fun scheduledNotices(): String = JSONArray(
        scheduledRows.filter { it.getString("state") in listOf("late", "failed", "unknown") && !it.getBoolean("notified") },
    ).toString()

    @Synchronized
    override fun scheduledNoticed(id: String) {
        row(id).put("notified", true)
    }

    @Volatile var closed = false
    override fun close() { closed = true }

    // People. The engine's rules, as simply as the screens need them.

    private val persons = linkedMapOf<ChatKey, Long>()
    private var lastPerson = 0L
    private val personNames = mutableMapOf<Long, String>()
    private val personPictures = mutableMapOf<Long, ChatKey>()
    private val dismissed = mutableSetOf<Set<ChatKey>>()

    /** The pictures the network has, by chat: a path. */
    val pictures = mutableMapOf<String, String>()

    /** The chats whose picture was asked for. */
    val pictureAsks = mutableListOf<String>()

    /** Every checkReplyTarget call and sendToPerson that was refused. */
    val refusedTargets = mutableListOf<Pair<Long, ChatKey>>()
    val linkCalls = mutableListOf<List<String>>()
    val splitCalls = mutableListOf<String>()

    private fun messenger(id: String) = ChatKey("messenger", id)

    @Synchronized
    override fun linkChat(network: String, chatID: String, isGroup: Boolean) {
        val key = ChatKey(network, chatID)
        if (isGroup) persons.remove(key) else persons.getOrPut(key) { ++lastPerson }
    }

    @Synchronized
    override fun personOf(network: String, chatID: String): Long {
        val key = ChatKey(network, chatID)
        if (network == "messenger" && key !in persons && chats[chatID]?.isGroup == false) persons[key] = ++lastPerson
        return persons[key] ?: 0
    }

    private fun chatEntries(): List<Chat> = chats.map { (id, chat) ->
        val last = stored.getValue(id).lastOrNull()
        val incoming = stored.getValue(id).filter { !it.getBoolean("fromMe") }.maxOfOrNull { it.getLong("timestampMS") } ?: 0
        personOf("messenger", id)
        Chat(
            messenger(id), chat.name, last?.getString("body") ?: "", last?.getLong("timestampMS") ?: 0,
            chat.isGroup, chat.unread, chat.muted, chat.request, lastIncomingMS = incoming, encrypted = chat.encrypted,
        )
    }

    /** What each network last told, in order. Each entry is the network and the keys of the chats it told. */
    val told = mutableListOf<Pair<String, List<ChatKey>>>()
    private val outside = mutableMapOf<String, List<Chat>>()

    @Synchronized
    override fun networkChanged(network: String, chats: String) {
        if (network == "messenger") return
        val parsed = parseExternal(chats)
        told += network to parsed.map { it.key }
        outside[network] = parsed
        // The engine links each one-to-one chat it learns of, once.
        for (chat in parsed) if (!chat.isGroup) persons.getOrPut(chat.key) { ++lastPerson }
    }

    val forgotten = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Synchronized
    override fun forgetNetwork(network: String) {
        forgotten += network
        outside.remove(network)
        persons.keys.removeAll { it.network == network }
    }

    private fun told(): List<Chat> = outside.values.flatten()

    private fun parseExternal(external: String): List<Chat> =
        JSONArray(external).let { array -> (0 until array.length()).map { i -> parsePeopleRowsChat(array.getJSONObject(i)) } }

    private fun parsePeopleRowsChat(json: JSONObject) = parsePeopleRows(
        JSONArray().put(
            JSONObject().put("personID", 0).put("name", "").put("preview", "").put("lastActivityMS", 0).put("unread", false)
                .put("muted", false).put("request", false).put("picture", JSONObject().put("network", "").put("chatID", ""))
                .put("members", JSONArray().put(json)),
        ).toString(),
    ).single().members.single()

    private fun members(personID: Long): List<Chat> {
        val all = chatEntries() + told()
        return all.filter { persons[it.key] == personID && !it.isGroup }
    }

    /** When set, the engine cannot say who the people are. */
    @Volatile var peopleError: String? = null

    @Synchronized
    override fun people(): String {
        peopleError?.let { error(it) }
        val all = chatEntries() + told()
        val rows = mutableListOf<JSONObject>()
        val grouped = all.groupBy { if (it.isGroup) null else persons[it.key] }
        fun row(person: Long, own: List<Chat>): JSONObject? {
            val sorted = own.sortedWith(compareByDescending<Chat> { it.lastActivityMS }.thenBy { it.key.network }.thenBy { it.key.id })
            val shown = sorted.filter { !it.archived }
            if (shown.isEmpty()) return null
            val name = personNames[person]?.takeIf { it.isNotEmpty() } ?: shown[0].name
            val picture = personPictures[person]?.takeIf { p -> sorted.any { it.key == p } } ?: shown[0].key
            return JSONObject().put("personID", person).put("name", name).put("preview", shown[0].preview)
                .put("lastActivityMS", shown[0].lastActivityMS).put("unread", shown.any { it.unread })
                .put("muted", shown.all { it.muted }).put("request", shown.all { it.request })
                .put("picture", JSONObject().put("network", picture.network).put("chatID", picture.id))
                .put("members", JSONArray(sorted.map { it.toMemberJSON() }))
        }
        for ((person, own) in grouped) {
            if (person != null) row(person, own)?.let(rows::add) else own.forEach { row(0, listOf(it))?.let(rows::add) }
        }
        // Chats nobody linked have no person: each is a row.
        // The engine's order: woken first, then pinned, then newest.
        fun keys(row: JSONObject) = (0 until row.getJSONArray("members").length()).map {
            row.getJSONArray("members").getJSONObject(it).let { m -> m.getString("network") to m.getString("chatID") }
        }
        fun woken(row: JSONObject) = keys(row).any { snoozes[it]?.woken == true }
        fun pinned(row: JSONObject) = keys(row).any { it in this.pinned }
        fun activity(row: JSONObject) =
            if (woken(row)) maxOf(row.getLong("lastActivityMS"), keys(row).maxOf { snoozes[it]?.untilMS ?: 0 }) else row.getLong("lastActivityMS")
        rows.sortWith(compareByDescending<JSONObject> { woken(it) }.thenByDescending { pinned(it) }.thenByDescending { activity(it) }.thenBy { it.getLong("personID") })
        return JSONArray(rows).toString()
    }

    @Synchronized
    override fun suggestions(): String {
        val all = (chatEntries() + told())
            .filter { !it.isGroup && !it.request && persons[it.key] != null }
        val out = mutableListOf<JSONObject>()
        val seen = mutableSetOf<Pair<Long, Long>>()
        for ((i, x) in all.withIndex()) for (y in all.drop(i + 1)) {
            val px = persons.getValue(x.key)
            val py = persons.getValue(y.key)
            if (px == py || x.key.network == y.key.network || setOf(x.key, y.key) in dismissed) continue
            val phone = x.phone.isNotEmpty() && x.phone == y.phone
            val name = x.name.isNotBlank() && x.name.trim().equals(y.name.trim(), ignoreCase = true)
            if (!phone && !name || !seen.add(minOf(px, py) to maxOf(px, py))) continue
            val (a, b) = if (px < py) x to y else y to x
            out += JSONObject().put("reason", if (phone) "phone" else "name")
                .put("a", a.toMemberJSON()).put("b", b.toMemberJSON())
                .put("personA", persons.getValue(a.key)).put("personB", persons.getValue(b.key))
        }
        return JSONArray(out).toString()
    }

    @Synchronized
    override fun dismissSuggestion(networkA: String, chatA: String, networkB: String, chatB: String) {
        dismissed += setOf(ChatKey(networkA, chatA), ChatKey(networkB, chatB))
    }

    @Synchronized
    override fun replyTargets(personID: Long): String {
        val own = members(personID).filter { !it.request }
            .sortedWith(
                compareBy<Chat> { it.archived }.thenBy { it.key.network == "sms" }.thenByDescending { it.lastIncomingMS }.thenByDescending { it.lastActivityMS }
                    .thenBy { it.key.network }.thenBy { it.key.id },
            )
        val default = own.firstOrNull()?.takeIf { !it.archived }?.key
        return JSONObject()
            .put("default", JSONObject().put("network", default?.network ?: "").put("chatID", default?.id ?: ""))
            .put("choices", JSONArray(own.map { it.toMemberJSON() })).toString()
    }

    @Synchronized
    override fun checkReplyTarget(personID: Long, network: String, chatID: String) {
        val key = ChatKey(network, chatID)
        if (persons[key] != personID || personID == 0L) {
            refusedTargets += personID to key
            error("that chat is not one of this person's")
        }
    }

    @Synchronized
    override fun linkChats(networkA: String, chatA: String, networkB: String, chatB: String) {
        linkCalls += listOf(networkA, chatA, networkB, chatB)
        val a = personOf(networkA, chatA)
        val b = personOf(networkB, chatB)
        check(a != 0L && b != 0L) { "only a one-to-one chat with a person can be linked" }
        // A message request among the Messenger chats is accepted first.
        for ((key, person) in persons.toMap()) if (person == b || person == a) {
            if (key.network == "messenger" && chats[key.id]?.request == true) {
                chats[key.id]?.request = false
                emit("chat", key.id)
            }
        }
        for ((key, person) in persons.toMap()) if (person == b) persons[key] = a
        folderBook.merged(from = b, into = a)
        personNames[b]?.let { personNames.putIfAbsent(a, it) }
    }

    @Synchronized
    override fun splitChat(network: String, chatID: String) {
        splitCalls += chatID
        val key = ChatKey(network, chatID)
        val person = persons[key] ?: return
        if (persons.values.count { it == person } > 1) {
            persons[key] = ++lastPerson
            folderBook.split(person, lastPerson)
        }
    }

    @Synchronized
    override fun setPersonName(personID: Long, name: String) {
        if (name.isBlank()) personNames.remove(personID) else personNames[personID] = name.trim()
    }

    @Synchronized
    override fun setPersonPicture(personID: Long, network: String, chatID: String) {
        if (chatID.isEmpty()) personPictures.remove(personID) else personPictures[personID] = ChatKey(network, chatID)
    }

    @Synchronized
    override fun profilePicture(chatID: String): String {
        pictureAsks += chatID
        return pictures[chatID].orEmpty()
    }

    // Folders are FakeFolders, called under this engine's lock.

    private val folderBook = FakeFolders(this)

    internal fun organiseChanged() = emit("organise", "")

    internal fun hasPerson(personID: Long) = persons.containsValue(personID)

    @Synchronized
    override fun folders(): String = folderBook.folders()
    @Synchronized
    override fun folderPeople(folderID: Long): String = folderBook.folderPeople(folderID)
    @Synchronized
    override fun createFolder(name: String, icon: String, rules: FolderRules): Long = folderBook.createFolder(name, icon, rules)
    @Synchronized
    override fun renameFolder(folderID: Long, name: String, icon: String) = folderBook.renameFolder(folderID, name, icon)
    @Synchronized
    override fun setFolderRules(folderID: Long, rules: FolderRules) = folderBook.setFolderRules(folderID, rules)
    @Synchronized
    override fun moveFolder(folderID: Long, up: Boolean) = folderBook.moveFolder(folderID, up)
    @Synchronized
    override fun deleteFolder(folderID: Long) = folderBook.deleteFolder(folderID)
    @Synchronized
    override fun addToFolder(folderID: Long, personID: Long) = folderBook.addToFolder(folderID, personID)
    @Synchronized
    override fun addChatToFolder(folderID: Long, network: String, chatID: String) = folderBook.addChatToFolder(folderID, network, chatID)
    @Synchronized
    override fun removeChatFromFolder(folderID: Long, network: String, chatID: String) = folderBook.removeChatFromFolder(folderID, network, chatID)
    @Synchronized
    override fun removeFromFolder(folderID: Long, personID: Long) = folderBook.removeFromFolder(folderID, personID)
}
