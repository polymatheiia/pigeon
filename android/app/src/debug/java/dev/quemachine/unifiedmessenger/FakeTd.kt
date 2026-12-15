package dev.quemachine.unifiedmessenger

import org.json.JSONObject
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

        fun user(id: Long, first: String, last: String = "") =
            obj("user", "id" to id, "first_name" to first, "last_name" to last, "type" to obj("userTypeRegular"))

        /** A chat with one person. */
        fun privateChat(id: Long, title: String, unread: Int = 0) =
            obj("chat", "id" to id, "type" to obj("chatTypePrivate", "user_id" to id), "title" to title, "unread_count" to unread)

        fun textContent(text: String) = obj("messageText", "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()))

        /** A text message in [chatID], from [from] (a user id), as TDLib sends it. */
        fun message(chatID: Long, id: Long, text: String, from: Long = chatID, outgoing: Boolean = false, date: Int = 1_700_000_000) =
            obj(
                "message",
                "id" to id,
                "chat_id" to chatID,
                "sender_id" to obj("messageSenderUser", "user_id" to from),
                "is_outgoing" to outgoing,
                "date" to date,
                "content" to textContent(text),
            )
    }
}
