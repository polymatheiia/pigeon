package dev.quemachine.unifiedmessenger

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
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
     * Also answers getScopeNotificationSettings from [scopeMute], getChatHistory from [history]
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
            val found = history[request.getLong("chat_id")].orEmpty().take(request.optInt("limit", 100))
            obj("messages", "total_count" to found.size, "messages" to found)
        }
        on("deleteChatHistory") { request ->
            update(obj("updateChatPosition", "chat_id" to request.getLong("chat_id"), "position" to position(order = 0)))
            ok()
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
        ) =
            obj(
                "message",
                "id" to id,
                "chat_id" to chatID,
                "sender_id" to obj("messageSenderUser", "user_id" to from),
                "is_outgoing" to outgoing,
                "date" to date,
                "content" to content,
            )
    }
}
