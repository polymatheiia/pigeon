package dev.quemachine.unifiedmessenger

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

    var haltedCode = ""
    var isLoggedIn = true
    var hasHistory = true
    var sendFailure: String? = null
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

    private class Entry(val name: String, var unread: Boolean, val muted: Boolean, var request: Boolean, val isGroup: Boolean)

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
    ) {
        chats[chatID] = Entry(name, unread, muted, request, isGroup)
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
    ) {
        val message = JSONObject()
            .put("id", id).put("chatID", chatID).put("senderID", if (fromMe) "me" else "bob")
            .put("senderName", if (fromMe) "" else "Bob").put("body", body).put("status", status)
            .put("timestampMS", timestampMS).put("fromMe", fromMe)
        media?.let {
            message.put(
                "media",
                JSONObject().put("kind", it.kind.name.lowercase()).put("name", it.name).put("mime", it.mime)
                    .put("size", it.size).put("path", it.path).put("width", it.width).put("height", it.height)
                    .put("durationMS", it.durationMS),
            )
        }
        stored.getValue(chatID).add(message)
        stored.getValue(chatID).sortBy { it.getLong("timestampMS") }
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

    fun halt(code: String) {
        haltedCode = code
        emit("state", "")
    }

    private fun emit(
        type: String,
        chatID: String,
        messageID: String = "",
        notify: Boolean = false,
        status: String = "",
    ) = listener(
        JSONObject().put("type", type).put("chatID", chatID)
            .put("messageID", messageID).put("notify", notify).put("status", status)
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

    override fun submitCookies(payload: String, userAgent: String): String {
        loginAnswers.add(payload)
        loginAgent = userAgent
        return nextStep()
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
        return nextStep()
    }

    override fun accountName() = accountName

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
                .put("unread", chat.unread).put("muted", chat.muted).put("request", chat.request)
        },
    ).toString()

    /** Pages of two, like the engine's pages of fifty. */
    @Synchronized
    override fun messages(chatID: String, beforeMS: Long, beforeID: String): String = JSONArray(
        stored[chatID].orEmpty()
            .filter {
                beforeMS <= 0 || it.getLong("timestampMS") < beforeMS ||
                    (it.getLong("timestampMS") == beforeMS && beforeID.isNotEmpty() && it.getString("id") < beforeID)
            }
            .takeLast(2),
    ).toString()

    override fun send(chatID: String, text: String): String {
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
        synchronized(this) { markedRead.add(chatID) }
    }

    @Synchronized
    override fun acceptRequest(chatID: String) {
        checkNotHalted()
        accepted.add(chatID)
        chats[chatID]?.request = false
    }

    @Synchronized
    override fun deleteRequest(chatID: String) {
        checkNotHalted()
        deleted.add(chatID)
        chats.remove(chatID)
        stored.remove(chatID)
    }

    override fun reconnectable() = reconnectable

    override fun reconnect() {
        reconnects++
    }

    override fun waitingUntil() = waitingUntil

    @Synchronized
    override fun loadOlder(chatID: String): Boolean {
        checkNotHalted()
        olderRequests++
        return true
    }

    override fun halted() = haltedCode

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

    @Synchronized
    override fun searchAll(query: String): String {
        searchedAll.add(query)
        searchAllFailure?.let { error(it) }
        val q = query.trim().lowercase()
        return JSONArray(
            searchHits.filter { q.isNotEmpty() && (it.chatName.lowercase().contains(q) || it.text.lowercase().contains(q)) }
                .sortedByDescending { it.timestampMS }.map {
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
    }

    @Synchronized
    override fun snooze(network: String, chatID: String, untilMS: Long) {
        organiseFailure?.let { error(it) }
        check(untilMS > nowMS) { "that time has already passed" }
        snoozes[network to chatID] = Snoozed(untilMS)
    }

    @Synchronized
    override fun unsnooze(network: String, chatID: String) {
        organiseFailure?.let { error(it) }
        snoozes.remove(network to chatID)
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
        val row = JSONObject().put("id", "s${++scheduledIDs}").put("network", network.ifEmpty { "messenger" })
            .put("chatID", chatID).put("body", text).put("sendAtMS", atMS).put("state", "scheduled").put("detail", "")
            .put("notified", false)
        scheduledRows.add(row)
        return row.toString()
    }

    @Synchronized
    override fun scheduledMessages(): String = JSONArray(scheduledRows.sortedBy { it.getLong("sendAtMS") }).toString()

    @Synchronized
    private fun row(id: String) = scheduledRows.first { it.getString("id") == id }

    @Synchronized
    override fun editScheduled(id: String, text: String) {
        row(id).put("body", text)
    }

    @Synchronized
    override fun moveScheduled(id: String, atMS: Long) {
        row(id).put("sendAtMS", atMS).put("state", "scheduled").put("detail", "").put("notified", false)
    }

    @Synchronized
    override fun cancelScheduled(id: String) {
        scheduledRows.remove(row(id))
    }

    @Synchronized
    override fun sendScheduledNow(id: String): String {
        val row = row(id)
        scheduledRows.remove(row)
        scheduledSent.add(row.getString("body"))
        return "sent-$id"
    }

    /** Sends the ones due, and only those still waiting for their time. */
    @Synchronized
    override fun runDue() {
        runDueCalls++
        for (row in scheduledRows.filter { it.getString("state") == "scheduled" && it.getLong("sendAtMS") <= nowMS }) {
            scheduledRows.remove(row)
            scheduledSent.add(row.getString("body"))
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

    override fun close() {}
}
