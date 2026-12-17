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

    private class Entry(
        val name: String,
        var unread: Boolean,
        val muted: Boolean,
        var request: Boolean,
        val isGroup: Boolean,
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
    override fun close() {}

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
    override fun unlinkChat(network: String, chatID: String) {
        persons.remove(ChatKey(network, chatID))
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
            chat.isGroup, chat.unread, chat.muted, chat.request, lastIncomingMS = incoming,
        )
    }

    private fun parseExternal(external: String): List<Chat> =
        JSONArray(external).let { array -> (0 until array.length()).map { i -> parsePeopleRowsChat(array.getJSONObject(i)) } }

    private fun parsePeopleRowsChat(json: JSONObject) = parsePeopleRows(
        JSONArray().put(
            JSONObject().put("personID", 0).put("name", "").put("preview", "").put("lastActivityMS", 0).put("unread", false)
                .put("muted", false).put("request", false).put("picture", JSONObject().put("Network", "").put("ChatID", ""))
                .put("members", JSONArray().put(json)),
        ).toString(),
    ).single().members.single()

    private fun members(personID: Long, external: List<Chat>): List<Chat> {
        val all = chatEntries() + external.filter { it.key.network != "messenger" }
        return all.filter { persons[it.key] == personID && !it.isGroup }
    }

    @Synchronized
    override fun people(external: String): String {
        val all = chatEntries() + parseExternal(external).filter { it.key.network != "messenger" }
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
                .put("picture", JSONObject().put("Network", picture.network).put("ChatID", picture.id))
                .put("members", JSONArray(sorted.map { it.toMemberJSON() }))
        }
        for ((person, own) in grouped) {
            if (person != null) row(person, own)?.let(rows::add) else own.forEach { row(0, listOf(it))?.let(rows::add) }
        }
        // Chats nobody linked have no person: each is a row.
        rows.sortWith(compareByDescending<JSONObject> { it.getLong("lastActivityMS") }.thenBy { it.getLong("personID") })
        return JSONArray(rows).toString()
    }

    @Synchronized
    override fun suggestions(external: String): String {
        val all = (chatEntries() + parseExternal(external).filter { it.key.network != "messenger" })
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
    override fun replyTargets(personID: Long, external: String): String {
        val own = members(personID, parseExternal(external)).filter { !it.request }
            .sortedWith(
                compareBy<Chat> { it.archived }.thenByDescending { it.lastIncomingMS }.thenByDescending { it.lastActivityMS }
                    .thenBy { it.key.network }.thenBy { it.key.id },
            )
        val default = own.firstOrNull()?.takeIf { !it.archived }?.key
        return JSONObject()
            .put("default", JSONObject().put("Network", default?.network ?: "").put("ChatID", default?.id ?: ""))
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
            if (key.network == "messenger") chats[key.id]?.request = false
        }
        for ((key, person) in persons.toMap()) if (person == b) persons[key] = a
        personNames[b]?.let { personNames.putIfAbsent(a, it) }
    }

    @Synchronized
    override fun splitChat(network: String, chatID: String) {
        splitCalls += chatID
        val key = ChatKey(network, chatID)
        val person = persons[key] ?: return
        if (persons.values.count { it == person } > 1) persons[key] = ++lastPerson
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
}
