package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A scripted TDLib, for tests. Debug builds only.
 *
 * Every answer and every update is delivered from one thread, in the order they were queued, so a
 * test sees what TDLib's receive loop would. A handler registered with [on] answers in its turn;
 * one registered with [onAsync] or [onLater] answers later, and the requests and updates queued
 * meanwhile go first.
 */
class FakeTd(script: FakeTd.() -> Unit = {}) : TdTransport {
    @Volatile override var onUpdate: (JSONObject) -> Unit = {}

    private val queue = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "fake-td").apply { isDaemon = true }
    }
    private val handlers = HashMap<String, (JSONObject, (JSONObject) -> Unit) -> Unit>()
    private val seen = mutableListOf<JSONObject>()

    @Volatile private var closed = false

    /** Every request, in the order it was sent, secrets included. For tests only. */
    val requests: List<JSONObject> get() = synchronized(seen) { seen.toList() }

    /** The requests of one type. */
    fun requests(type: String): List<JSONObject> = requests.filter { it.optString("@type") == type }

    /** TDLib asking for its parameters, as it does right after a client is created. */
    fun beginAuth() = update(authState("authorizationStateWaitTdlibParameters"))

    /** Answers ok to the requests the session sends once TDLib has its parameters. */
    fun acceptSetup() {
        for (type in listOf("setTdlibParameters", "setOption", "setLogVerbosityLevel", "setAutoDownloadSettings")) on(type) { ok() }
    }

    /**
     * A TDLib that logs in like the real one: parameters, then the phone number, then the code
     * (a wrong one is answered PHONE_CODE_INVALID and changes nothing), then the two-step
     * [password] when there is one (a wrong one is PASSWORD_HASH_INVALID), then Ready, and getMe.
     */
    fun scriptLogin(code: String = "12345", password: String? = null, codeLength: Int = 5, userID: Long = 42) {
        acceptSetup()
        on("setTdlibParameters") { update(authState("authorizationStateWaitPhoneNumber")); ok() }
        on("setAuthenticationPhoneNumber") {
            update(authState("authorizationStateWaitCode", "code_info" to obj("authenticationCodeInfo", "type" to obj("authenticationCodeTypeTelegramMessage", "length" to codeLength))))
            ok()
        }
        on("checkAuthenticationCode") { request ->
            when {
                request.optString("code") != code -> error(400, "PHONE_CODE_INVALID")
                password != null -> {
                    update(authState("authorizationStateWaitPassword", "password_hint" to "your pet"))
                    ok()
                }
                else -> {
                    update(authState("authorizationStateReady"))
                    ok()
                }
            }
        }
        on("checkAuthenticationPassword") { request ->
            if (request.optString("password") != password) {
                error(400, "PASSWORD_HASH_INVALID")
            } else {
                update(authState("authorizationStateReady"))
                ok()
            }
        }
        on("getMe") { user(userID, "Me") }
    }

    /** What getChatHistory answers, newest first, per chat id. */
    val history = ConcurrentHashMap<Long, List<JSONObject>>()

    /** What the network has beyond [history]: a getChatHistory that is not only_local brings it onto the phone. */
    val remote = ConcurrentHashMap<Long, List<JSONObject>>()

    /** What getUser answers. */
    val users = ConcurrentHashMap<Long, JSONObject>()

    /** What getScopeNotificationSettings answers as mute_for, by scope type (e.g. notificationSettingsScopeGroupChats). */
    val scopeMute = ConcurrentHashMap<String, Int>()

    /** Answers getMe and the setup requests: a TDLib that is logged in once the test sends Ready. */
    fun scriptReady(userID: Long = 42) {
        acceptSetup()
        on("getMe") { user(userID, "Me") }
    }

    /**
     * What TDLib does with the chat list once the app asks: [entities] (users, groups, supergroups) come
     * as their updates with the first loadChats; every loadChats then delivers the next [pageSize] of
     * [chats] as updateNewChat and answers ok, and answers error 404 when there is nothing left.
     * Also answers getScopeNotificationSettings from [scopeMute], getChatHistory from [history],
     * searchChatMessages from [history] and [remote],
     * and deleteChatHistory, which takes the chat off the main list.
     */
    fun scriptChats(chats: List<JSONObject>, entities: List<JSONObject> = emptyList(), pageSize: Int = 100) {
        var served = 0
        var sentEntities = false
        on("loadChats") {
            if (!sentEntities) {
                sentEntities = true
                entities.forEach { update(entityUpdate(it)) }
            }
            val page = chats.drop(served).take(pageSize)
            if (page.isEmpty()) {
                error(404, "Not Found")
            } else {
                served += page.size
                page.forEach { update(obj("updateNewChat", "chat" to it)) }
                ok()
            }
        }
        on("getScopeNotificationSettings") { request ->
            scopeSettings(scopeMute[request.getJSONObject("scope").getString("@type")] ?: 0)
        }
        on("getChatHistory") { request ->
            val chat = request.getLong("chat_id")
            val from = request.optLong("from_message_id")
            val local = request.optBoolean("only_local")
            val have = history[chat].orEmpty()
            // What TDLib holds on the phone; a request to the network brings the rest in.
            val pool = if (local) have else (have + remote[chat].orEmpty()).distinctBy { it.getLong("id") }
            val page = pool.sortedByDescending { it.getLong("id") }
                .filter { from == 0L || it.getLong("id") <= from }
                .take(request.optInt("limit", 100))
            if (!local) history[chat] = (have + page).distinctBy { it.getLong("id") }.sortedByDescending { it.getLong("id") }
            refreshed(obj("messages", "total_count" to page.size, "messages" to page))
        }
        // The server's search in one chat: it finds what is not on the phone, and brings nothing of the thread onto it.
        on("searchChatMessages") { request ->
            val chat = request.getLong("chat_id")
            val sender = request.optJSONObject("sender_id")?.optLong("user_id") ?: 0L
            val found = (history[chat].orEmpty() + remote[chat].orEmpty()).distinctBy { it.getLong("id") }
                .filter { sender == 0L || it.getJSONObject("sender_id").optLong("user_id") == sender }
                .sortedByDescending { it.getLong("id") }
                .take(request.getInt("limit"))
            obj("foundChatMessages", "total_count" to found.size, "messages" to found, "next_from_message_id" to 0)
        }
        on("deleteChatHistory") { request ->
            update(obj("updateChatPosition", "chat_id" to request.getLong("chat_id"), "position" to position(order = 0)))
            ok()
        }
    }



    /** The state of every file a download has finished, by id: messages show it from then on. */
    val files = ConcurrentHashMap<Int, JSONObject>()

    /** Where a download lands: a test that reads the file writes it here. */
    var landing: (Int) -> String = { "/data/tdlib/files/f$it" }

    /** [json] with the files in it as they are now. */
    private fun refreshed(json: JSONObject): JSONObject {
        fun walk(value: Any?): Any? {
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) value.put(i, walk(value.get(i)))
                is JSONObject -> {
                    if (value.optString("@type") == "file") files[value.optInt("id")]?.let { return copy(it) }
                    for (name in value.keys().asSequence().toList()) value.put(name, walk(value.get(name)))
                }
            }
            return value
        }
        return walk(copy(json)) as JSONObject
    }

    /**
     * downloadFile as TDLib does it: answers with the file downloading, then reports each of [steps] (bytes so
     * far) and completes it at [path]; or, with [failsLater], reports that it stopped. [failWith] makes the request
     * itself fail with that code. A download waits for [gate] before it reports anything. cancelDownloadFile and
     * optimizeStorage are answered, and their requests kept.
     */
    fun scriptDownloads(
        size: Long = 1000,
        path: (Int) -> String = { landing(it) },
        steps: List<Long> = emptyList(),
        failWith: Int? = null,
        failsLater: Boolean = false,
        gate: CountDownLatch? = null,
    ) {
        onAsync("downloadFile") { request, reply ->
            val id = request.getInt("file_id")
            if (failWith != null) {
                reply(error(failWith, "Not Found"))
                return@onAsync
            }
            reply(file(id, size, active = true))
            Thread {
                if (gate != null && !gate.await(10, TimeUnit.SECONDS)) return@Thread
                for (done in steps) update(obj("updateFile", "file" to file(id, size, active = true, downloaded = done)))
                if (failsLater) {
                    update(obj("updateFile", "file" to file(id, size, active = false)))
                } else {
                    files[id] = file(id, size, path(id), complete = true, downloaded = size)
                    update(obj("updateFile", "file" to files[id]))
                }
            }.apply { isDaemon = true }.start()
        }
        on("cancelDownloadFile") { ok() }
        // The file goes, and may be downloaded again.
        onAsync("deleteFile") { request, reply ->
            val id = request.getInt("file_id")
            files[id]?.optJSONObject("local")?.optString("path")?.let { java.io.File(it).delete() }
            files[id] = file(id, size)
            reply(ok())
            update(obj("updateFile", "file" to files[id]))
        }
        on("optimizeStorage") { obj("storageStatistics", "size" to 0, "count" to 0, "by_chat" to emptyList<Any>()) }
    }


    /** What searchPublicChat answers, by username (without the @). */
    val publicChats = ConcurrentHashMap<String, JSONObject>()

    /** The chats createPrivateChat and createNewBasicGroupChat made, which getChat answers. They are in no list yet. */
    val madeChats = ConcurrentHashMap<Long, JSONObject>()

    /** What createNewBasicGroupChat answers instead of making the group, when set; and who it could not add. */
    @Volatile var groupError: JSONObject? = null
    @Volatile var groupFailedMembers: List<Long> = emptyList()
    private val nextGroup = AtomicLong(100)

    /** The requests of Task 11: searching, making a chat with one person and a group. Users come from [users]. */
    fun scriptNewChats() {
        fun nameOf(user: JSONObject) = listOf(user.optString("first_name"), user.optString("last_name")).filter { it.isNotBlank() }.joinToString(" ")
        on("searchContacts") { request ->
            val query = request.getString("query").lowercase()
            val ids = users.values
                .filter { it.optBoolean("is_contact") && nameOf(it).lowercase().contains(query) }
                .map { it.getLong("id") }
                .take(request.optInt("limit", 20))
            obj("users", "total_count" to ids.size, "user_ids" to ids)
        }
        on("searchPublicChat") { request -> publicChats[request.getString("username")] ?: error(400, "USERNAME_NOT_OCCUPIED") }
        on("createPrivateChat") { request ->
            val id = request.getLong("user_id")
            val user = users[id] ?: return@on error(404, "User not found")
            madeChats.getOrPut(id) { chat(id, privateType(id), nameOf(user), positions = emptyList()) }
        }
        on("createNewBasicGroupChat") { request ->
            groupError ?: run {
                val group = nextGroup.incrementAndGet()
                val id = basicGroupChatID(group)
                madeChats[id] = chat(id, basicGroupType(group), request.getString("title"), positions = emptyList())
                obj("createdBasicGroupChat", "chat_id" to id, "failed_to_add_members" to groupFailedMembers.map { obj("failedToAddMember", "user_id" to it) })
            }
        }
        on("getChat") { request -> madeChats[request.getLong("chat_id")] ?: error(404, "Chat not found") }
    }

    private val nextTemporary = AtomicLong(1_000_000)
    private val nextServer = AtomicLong(5_000)
    private val attempts = AtomicInteger()

    /**
     * Sending as TDLib does it: sendMessage and resendMessages answer with the message still pending, and
     * [delayMS] later (at once when 0) it either went, with a number of its own, or failed. [fails] says, by
     * the attempt's number (1 for the first), whether that one fails. A failed message stays in [history] with
     * the failed state; a resend takes it out.
     */
    fun scriptSending(me: Long, delayMS: Long = 0, fails: (Int) -> Boolean = { false }) {
        fun begin(chat: Long, content: JSONObject): JSONObject {
            val temporary = nextTemporary.incrementAndGet()
            val pending = message(chat, temporary, "", from = me, outgoing = true, date = 1_700_001_000, content = content, sending = obj("messageSendingStatePending"))
            history[chat] = listOf(pending) + history[chat].orEmpty()
            val attempt = attempts.incrementAndGet()
            val finish = {
                val ok = !fails(attempt)
                val number = if (ok) nextServer.incrementAndGet() else temporary
                val final = message(
                    chat, number, "", from = me, outgoing = true, date = 1_700_001_000, content = content,
                    sending = if (ok) null else obj("messageSendingStateFailed", "error" to obj("error", "code" to 500, "message" to "NOPE"), "can_retry" to true),
                )
                history[chat] = listOf(final) + history[chat].orEmpty().filter { it.getLong("id") != temporary }
                update(obj(if (ok) "updateMessageSendSucceeded" else "updateMessageSendFailed", "message" to final, "old_message_id" to temporary))
            }
            if (delayMS <= 0) finish() else queue.schedule({ finish() }, delayMS, TimeUnit.MILLISECONDS)
            return pending
        }
        on("sendMessage") { request -> begin(request.getLong("chat_id"), contentOf(request.getJSONObject("input_message_content"))) }
        on("resendMessages") { request ->
            val chat = request.getLong("chat_id")
            val ids = request.getJSONArray("message_ids")
            val again = (0 until ids.length()).map { i ->
                val old = history[chat].orEmpty().first { it.getLong("id") == ids.getLong(i) }
                history[chat] = history[chat].orEmpty().filter { it !== old }
                begin(chat, old.getJSONObject("content"))
            }
            obj("messages", "total_count" to again.size, "messages" to again)
        }
        on("getMessage") { request ->
            history[request.getLong("chat_id")].orEmpty().firstOrNull { it.getLong("id") == request.getLong("message_id") }
                ?.let(::refreshed) ?: error(404, "Message not found")
        }
        on("getUser") { request -> users[request.getLong("user_id")] ?: error(404, "User not found") }
        for (type in listOf("viewMessages", "openChat", "closeChat")) on(type) { ok() }
    }

    /** Makes the message actions of [scriptActions] fail with this TDLib message. */
    @Volatile var actionError: String? = null

    /**
     * Message actions as TDLib does them: reactions, editing and deleting change the message in [history] and
     * report it as an update; getMessageLocally answers from [history]. Reactions of the owner are [me]'s.
     */
    fun scriptActions(me: Long) {
        fun find(request: JSONObject) = history[request.getLong("chat_id")].orEmpty().firstOrNull { it.getLong("id") == request.getLong("message_id") }
        fun fail(): JSONObject? = actionError?.let { error(400, it) }
        fun reacted(request: JSONObject, change: (MutableList<JSONObject>, String) -> Unit): JSONObject {
            fail()?.let { return it }
            val message = find(request) ?: return error(404, "Message not found")
            val emoji = request.getJSONObject("reaction_type").getString("emoji")
            val list = (message.optJSONObject("interaction_info")?.optJSONArray("reactions")?.let { all -> (0 until all.length()).map { all.getJSONObject(it) } } ?: emptyList()).toMutableList()
            change(list, emoji)
            val info = obj("messageInteractionInfo", "reactions" to org.json.JSONArray(list))
            message.put("interaction_info", info)
            update(obj("updateMessageInteractionInfo", "chat_id" to message.getLong("chat_id"), "message_id" to message.getLong("id"), "interaction_info" to info))
            return ok()
        }
        on("getMessageLocally") { request -> find(request)?.let(::refreshed) ?: error(404, "Message not found") }
        on("addMessageReaction") { request ->
            reacted(request) { list, emoji ->
                val existing = list.firstOrNull { it.getJSONObject("type").getString("emoji") == emoji }
                if (existing != null) {
                    existing.put("total_count", existing.getInt("total_count") + 1).put("is_chosen", true)
                } else {
                    list.add(reaction(emoji, 1, chosen = true, me))
                }
            }
        }
        on("removeMessageReaction") { request ->
            reacted(request) { list, emoji ->
                val existing = list.firstOrNull { it.getJSONObject("type").getString("emoji") == emoji } ?: return@reacted
                if (existing.getInt("total_count") <= 1) list.remove(existing) else existing.put("total_count", existing.getInt("total_count") - 1).put("is_chosen", false)
            }
        }
        on("editMessageText") { request ->
            fail() ?: run {
                val message = find(request) ?: return@run error(404, "Message not found")
                message.put("content", contentOf(request.getJSONObject("input_message_content"))).put("edit_date", 1_700_002_000)
                update(obj("updateMessageContent", "chat_id" to message.getLong("chat_id"), "message_id" to message.getLong("id"), "new_content" to message.getJSONObject("content")))
                message
            }
        }
        on("deleteMessages") { request ->
            fail() ?: run {
                val chat = request.getLong("chat_id")
                val ids = request.getJSONArray("message_ids")
                val gone = (0 until ids.length()).map { ids.getLong(it) }
                history[chat] = history[chat].orEmpty().filter { it.getLong("id") !in gone }
                update(obj("updateDeleteMessages", "chat_id" to chat, "message_ids" to org.json.JSONArray(gone), "is_permanent" to true, "from_cache" to false))
                ok()
            }
        }
    }

    private val nextFile = AtomicInteger(700)

    /** The content a sent input message becomes, with a file of its own. */
    private fun contentOf(input: JSONObject): JSONObject {
        fun fileAt(name: String): Pair<JSONObject, java.io.File> {
            val local = java.io.File(input.getJSONObject(name).getString("path"))
            return file(nextFile.incrementAndGet(), size = local.length()) to local
        }
        return when (input.getString("@type")) {
            "inputMessageText" -> textContent(input.getJSONObject("text").getString("text"))
            "inputMessagePhoto" -> photoContent(fileAt("photo").first, input.optInt("width"), input.optInt("height"))
            "inputMessageVideo" -> fileAt("video").let { (f, local) ->
                videoContent(f, input.optInt("duration"), input.optInt("width"), input.optInt("height"), name = local.name)
            }
            "inputMessageVoiceNote" -> voiceContent(fileAt("voice_note").first, input.optInt("duration"))
            "inputMessageAudio" -> fileAt("audio").let { (f, local) -> audioContent(f, input.optInt("duration"), name = local.name) }
            "inputMessageDocument" -> fileAt("document").let { (f, local) -> documentContent(f, name = local.name) }
            else -> obj("messageUnsupported")
        }
    }

    init {
        script()
    }

    /** Answers a request of this type, in its turn. */
    fun on(type: String, answer: (JSONObject) -> JSONObject) {
        handlers[type] = { request, reply -> reply(answer(request)) }
    }

    /**
     * Answers a request of this type whenever [handler] calls `reply`, from any thread. Until then
     * the request stays open; whatever is queued after it is delivered first.
     */
    fun onAsync(type: String, handler: (JSONObject, (JSONObject) -> Unit) -> Unit) {
        handlers[type] = { request, reply ->
            handler(request) { answer ->
                val copy = copy(answer)
                enqueue { reply(copy) }
            }
        }
    }

    /** Answers a request of this type [delayMS] after it was taken, behind whatever is delivered in between. */
    fun onLater(type: String, delayMS: Long, answer: (JSONObject) -> JSONObject) {
        onAsync(type) { request, reply ->
            val answered = answer(request)
            queue.schedule({ reply(answered) }, delayMS, TimeUnit.MILLISECONDS)
        }
    }

    /** A barrier: returns when everything queued before the call (answers and updates) has been delivered. */
    fun idle() {
        runCatching { queue.submit {}.get(10, TimeUnit.SECONDS) }
    }

    /** Queues an update, behind everything queued before it. */
    fun update(json: JSONObject) {
        val copy = copy(json)
        enqueue { onUpdate(copy) }
    }

    override fun send(request: JSONObject, answered: ((JSONObject) -> Unit)?) {
        check(!closed) { "Telegram did not answer" }
        val copy = copy(request)
        synchronized(seen) { seen.add(copy) }
        queue.execute {
            val type = copy.optString("@type")
            val handler = handlers[type]
            // Delivered here, where it stands in the queue, unless the handler answers later.
            val reply = { answer: JSONObject -> answered?.invoke(copy(answer)); Unit }
            if (handler == null) {
                reply(error(404, "unhandled $type"))
            } else {
                try {
                    handler(copy, reply)
                } catch (e: Exception) {
                    reply(error(500, "handler failed: ${e.javaClass.simpleName}"))
                }
            }
        }
    }

    override fun close() {
        closed = true
        queue.shutdownNow()
    }

    private fun enqueue(task: () -> Unit) {
        try {
            queue.execute(task)
        } catch (e: RejectedExecutionException) {
            // Closed: nothing more is delivered.
        }
    }

    private fun copy(json: JSONObject) = JSONObject(json.toString())

    companion object {
        fun ok() = obj("ok")

        fun error(code: Int, message: String) = obj("error", "code" to code, "message" to message)

        /** An updateAuthorizationState, e.g. authState("authorizationStateWaitCode"). */
        fun authState(type: String, vararg fields: Pair<String, Any?>) =
            obj("updateAuthorizationState", "authorization_state" to obj(type, *fields))

        fun user(id: Long, first: String, last: String = "", contact: Boolean = false, bot: Boolean = false) =
            obj(
                "user", "id" to id, "first_name" to first, "last_name" to last, "is_contact" to contact,
                "type" to obj(if (bot) "userTypeBot" else "userTypeRegular"),
            )

        fun basicGroup(id: Long) = obj("basicGroup", "id" to id, "is_active" to true)

        fun supergroup(id: Long, channel: Boolean = false, forum: Boolean = false) =
            obj("supergroup", "id" to id, "is_channel" to channel, "is_forum" to forum)

        /** The update that tells the app about a user, basicGroup or supergroup object. */
        fun entityUpdate(entity: JSONObject): JSONObject = when (val type = entity.getString("@type")) {
            "user" -> obj("updateUser", "user" to entity)
            "basicGroup" -> obj("updateBasicGroup", "basic_group" to entity)
            "supergroup" -> obj("updateSupergroup", "supergroup" to entity)
            else -> error("not an entity: $type")
        }

        /** The chat id TDLib gives a basic group, and a supergroup or channel. */
        fun basicGroupChatID(groupID: Long) = -groupID

        fun supergroupChatID(supergroupID: Long) = -1_000_000_000_000L - supergroupID

        fun privateType(userID: Long) = obj("chatTypePrivate", "user_id" to userID)

        fun basicGroupType(groupID: Long) = obj("chatTypeBasicGroup", "basic_group_id" to groupID)

        fun supergroupType(supergroupID: Long, channel: Boolean = false) =
            obj("chatTypeSupergroup", "supergroup_id" to supergroupID, "is_channel" to channel)

        fun secretType(secretChatID: Int, userID: Long) =
            obj("chatTypeSecret", "secret_chat_id" to secretChatID, "user_id" to userID)

        /** A place in a chat list ("chatListMain" or "chatListArchive"); order 0 means not in the list. */
        fun position(order: Long = 1L shl 40, list: String = "chatListMain") =
            obj("chatPosition", "list" to obj(list), "order" to order, "is_pinned" to false)

        /** use_default_mute_for true makes the scope's setting count. */
        fun notificationSettings(
            muteFor: Int = 0,
            useDefault: Boolean = true,
            disableMentions: Boolean = false,
            useDefaultMentions: Boolean = true,
        ) = obj(
            "chatNotificationSettings",
            "use_default_mute_for" to useDefault,
            "mute_for" to muteFor,
            "use_default_disable_mention_notifications" to useDefaultMentions,
            "disable_mention_notifications" to disableMentions,
        )

        fun scopeSettings(muteFor: Int = 0, disableMentions: Boolean = false) =
            obj("scopeNotificationSettings", "mute_for" to muteFor, "disable_mention_notifications" to disableMentions)

        /**
         * A chat as updateNewChat carries it. In the main list unless [positions] says otherwise;
         * [last] is its newest message.
         */
        fun chat(
            id: Long,
            type: JSONObject,
            title: String,
            unread: Int = 0,
            last: JSONObject? = null,
            positions: List<JSONObject> = listOf(position()),
            markedUnread: Boolean = false,
            mentions: Int = 0,
            settings: JSONObject = notificationSettings(),
        ) = obj(
            "chat", "id" to id, "type" to type, "title" to title, "unread_count" to unread,
            "is_marked_as_unread" to markedUnread, "unread_mention_count" to mentions,
            "last_message" to last, "positions" to positions, "notification_settings" to settings,
        )

        /** A chat with one person. */
        fun privateChat(id: Long, title: String, unread: Int = 0) =
            obj("chat", "id" to id, "type" to obj("chatTypePrivate", "user_id" to id), "title" to title, "unread_count" to unread)


        /** A TDLib file; its path is only good once [complete]. */
        fun file(id: Int, size: Long = 1000, path: String = "", complete: Boolean = false, active: Boolean = false, downloaded: Long = 0) =
            obj(
                "file", "id" to id, "size" to size, "expected_size" to size,
                "local" to obj(
                    "localFile", "path" to path, "can_be_downloaded" to true, "is_downloading_active" to active,
                    "is_downloading_completed" to complete, "downloaded_size" to downloaded,
                ),
                "remote" to obj("remoteFile", "id" to "remote$id", "unique_id" to "unique$id"),
            )

        fun caption(text: String) = obj("formattedText", "text" to text, "entities" to emptyList<Any>())

        /** A photo with a small size and [file] as its largest. */
        fun photoContent(largest: JSONObject, width: Int = 1280, height: Int = 720, caption: String = "") = obj(
            "messagePhoto",
            "photo" to obj(
                "photo",
                "sizes" to listOf(
                    obj("photoSize", "type" to "s", "photo" to file(900_000 + largest.getInt("id")), "width" to width / 10, "height" to height / 10),
                    obj("photoSize", "type" to "x", "photo" to largest, "width" to width, "height" to height),
                ),
            ),
            "caption" to caption(caption),
        )

        fun videoContent(file: JSONObject, seconds: Int = 12, width: Int = 640, height: Int = 360, name: String = "clip.mp4", mime: String = "video/mp4", caption: String = "") =
            obj(
                "messageVideo",
                "video" to obj("video", "duration" to seconds, "width" to width, "height" to height, "file_name" to name, "mime_type" to mime, "video" to file),
                "caption" to caption(caption),
            )

        fun voiceContent(file: JSONObject, seconds: Int = 5, mime: String = "audio/ogg") =
            obj("messageVoiceNote", "voice_note" to obj("voiceNote", "duration" to seconds, "mime_type" to mime, "voice" to file), "caption" to caption(""))

        fun audioContent(file: JSONObject, seconds: Int = 200, name: String = "song.mp3", mime: String = "audio/mpeg", caption: String = "") =
            obj(
                "messageAudio",
                "audio" to obj("audio", "duration" to seconds, "file_name" to name, "mime_type" to mime, "audio" to file),
                "caption" to caption(caption),
            )

        fun documentContent(file: JSONObject, name: String = "report.pdf", mime: String = "application/pdf", caption: String = "") =
            obj("messageDocument", "document" to obj("document", "file_name" to name, "mime_type" to mime, "document" to file), "caption" to caption(caption))

        fun stickerContent(file: JSONObject, format: String = "stickerFormatWebp") =
            obj("messageSticker", "sticker" to obj("sticker", "width" to 512, "height" to 512, "format" to obj(format), "sticker" to file))

        fun animationContent(file: JSONObject, seconds: Int = 3, caption: String = "") =
            obj(
                "messageAnimation",
                "animation" to obj("animation", "duration" to seconds, "width" to 320, "height" to 240, "file_name" to "funny.mp4", "mime_type" to "video/mp4", "animation" to file),
                "caption" to caption(caption),
            )

        /** A reaction to a message as TDLib reports it: [senders] are the users who reacted, the newest first. */
        fun reaction(emoji: String, total: Int, chosen: Boolean, vararg senders: Long) = obj(
            "messageReaction",
            "type" to obj("reactionTypeEmoji", "emoji" to emoji),
            "total_count" to total,
            "is_chosen" to chosen,
            "recent_sender_ids" to org.json.JSONArray(senders.map { obj("messageSenderUser", "user_id" to it) }),
        )

        fun textContent(text: String) = obj("messageText", "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()))

        /** A text message in [chatID], from [from] (a user id), as TDLib sends it. */
        fun message(
            chatID: Long,
            id: Long,
            text: String,
            from: Long = chatID,
            outgoing: Boolean = false,
            date: Int = 1_700_000_000,
            content: JSONObject = textContent(text),
            sending: JSONObject? = null,
            mention: Boolean = false,
        ) =
            obj(
                "message",
                "sending_state" to sending,
                "contains_unread_mention" to (if (mention) true else null),
                "id" to id,
                "chat_id" to chatID,
                "sender_id" to obj("messageSenderUser", "user_id" to from),
                "is_outgoing" to outgoing,
                "date" to date,
                "content" to content,
            )
    }
}
