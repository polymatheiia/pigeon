package dev.polymatheiia.pigeon

import org.json.JSONObject
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Telegram needs the owner's own api_id and api_hash (local.properties); without them it is not offered. */
object Telegram {
    val configured: Boolean get() = BuildConfig.TELEGRAM_API_ID != 0 && BuildConfig.TELEGRAM_API_HASH.isNotEmpty()
}

/** Builds a TDLib object: {"@type": type, ...}. A field whose value is null is left out. */
fun obj(type: String, vararg fields: Pair<String, Any?>): JSONObject {
    val json = JSONObject().put("@type", type)
    for ((name, value) in fields) if (value != null) json.put(name, JSONObject.wrap(value))
    return json
}

/** TDLib's JSON interface, seen from the app. */
interface TdTransport {
    /** Everything that is not an answer, in order, on one thread. */
    var onUpdate: (JSONObject) -> Unit

    /** [answered] gets the response, an "error" object included, on the same thread as the updates. */
    fun send(request: JSONObject, answered: ((JSONObject) -> Unit)? = null)

    /** Called once [onUpdate] is set: TDLib tells a client nothing until that client has sent something. */
    fun start() {}

    fun close()
}

/** What TDLib answered with an "error" object. */
class TdError(val code: Int, message: String) : Exception(message)

/** Calls that wait for their answer, over a [TdTransport]. */
class TdClient(val transport: TdTransport, private val timeoutMS: Long = 30_000) {
    private class Waiter {
        val done = CountDownLatch(1)
        @Volatile var answer: JSONObject? = null
    }

    private val waiting = ConcurrentHashMap.newKeySet<Waiter>()

    @Volatile private var closed = false

    var onUpdate: (JSONObject) -> Unit
        get() = transport.onUpdate
        set(value) {
            transport.onUpdate = value
        }

    /** Blocks. Throws [TdError] on an "error" answer and IllegalStateException on a timeout or after close. */
    fun call(request: JSONObject): JSONObject {
        check(!closed) { NO_ANSWER }
        val waiter = Waiter()
        waiting.add(waiter)
        try {
            // A close between the check and the add would have missed this waiter.
            check(!closed) { NO_ANSWER }
            transport.send(request) { answer ->
                waiter.answer = answer
                waiter.done.countDown()
            }
            waiter.done.await(timeoutMS, TimeUnit.MILLISECONDS)
        } finally {
            waiting.remove(waiter)
        }
        val answer = waiter.answer ?: throw IllegalStateException(NO_ANSWER)
        if (answer.optString("@type") == "error") throw TdError(answer.optInt("code"), answer.optString("message"))
        return answer
    }

    /** Fire and forget: nothing waits for the answer. */
    fun send(request: JSONObject) = transport.send(request)

    /** Fails every waiting call at once. */
    fun close() {
        closed = true
        for (waiter in waiting) waiter.done.countDown()
        transport.close()
    }

    private companion object {
        const val NO_ANSWER = "Telegram did not answer"
    }
}

/** One TDLib client's strings: a request goes in, whatever TDLib sends for it comes to [receiver] on one thread. */
interface TdWire {
    var receiver: (String) -> Unit

    fun send(json: String)

    fun close()
}

/** Puts an @extra on each request, hands the answer to whoever sent it, and the rest on as updates. */
class JsonTransport(private val wire: TdWire) : TdTransport {
    override var onUpdate: (JSONObject) -> Unit = {}

    private val counter = AtomicLong()
    private val pending = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    private val closed = AtomicBoolean()

    init {
        wire.receiver = ::receive
    }

    override fun send(request: JSONObject, answered: ((JSONObject) -> Unit)?) {
        check(!closed.get()) { "Telegram did not answer" }
        // A copy, so the caller's object stays as it was. Without an @extra the answer would look like an update.
        val extra = counter.incrementAndGet().toString()
        val copy = JSONObject(request.toString()).put("@extra", extra)
        pending[extra] = answered ?: {}
        try {
            wire.send(copy.toString())
        } catch (e: Throwable) {
            pending.remove(extra)
            throw e
        }
    }

    private fun receive(text: String) {
        if (closed.get()) return
        try {
            val json = JSONObject(text)
            val extra = json.opt("@extra")
            json.remove("@extra")
            json.remove("@client_id")
            if (extra is String) pending.remove(extra)?.invoke(json) else onUpdate(json)
        } catch (e: Exception) {
            // A bad message or a failing handler must not stop the thread every update comes on.
            // Nothing is logged: it would carry what the message held.
        }
    }

    override fun start() = send(obj("getOption", "name" to "version"))

    override fun close() {
        if (closed.compareAndSet(false, true)) wire.close()
    }
}

/** TDLib's own JSON interface, loaded by reflection so the app builds and runs without it. */
object TdJson {
    private class Api(val createClientId: Method, val send: Method, val receive: Method, val execute: Method)

    private val api: Api? by lazy {
        try {
            val jsonClient = Class.forName("org.drinkless.tdlib.JsonClient")
            Api(
                jsonClient.getMethod("createClientId"),
                jsonClient.getMethod("send", Int::class.javaPrimitiveType, String::class.java),
                jsonClient.getMethod("receive", Double::class.javaPrimitiveType),
                jsonClient.getMethod("execute", String::class.java),
            ).also {
                // TDLib then writes no log lines.
                it.execute.invoke(null, """{"@type":"setLogVerbosityLevel","new_verbosity_level":0}""")
            }
        } catch (e: Throwable) {
            // Not there, or its native library did not load.
            null
        }
    }

    fun available(): Boolean = api != null

    /** A new TDLib client. Throws IllegalStateException("TDLib is not built into this app") without the library. */
    fun open(): TdTransport {
        val api = api ?: throw IllegalStateException("TDLib is not built into this app")
        return JsonTransport(Wire(api, hub))
    }

    private const val CLOSE_WAIT_MS = 10_000L

    /** TDLib's receive may be called from one thread only, and brings the answers of every client: this is it. */
    private val hub by lazy { TdHub(receive = { api!!.receive.invoke(null, 1.0) as String? }) }

    private class Wire(private val api: Api, private val hub: TdHub) : TdWire {
        override var receiver: (String) -> Unit = {}
        @Volatile private var closed = false
        private val id = api.createClientId.invoke(null) as Int

        init {
            hub.add(id, this)
        }

        override fun send(json: String) {
            check(!closed) { "Telegram did not answer" }
            api.send.invoke(null, id, json)
        }

        /** Returns once TDLib has let go of its directory, so that it can be opened again or removed. */
        override fun close() {
            closed = true
            if (!hub.hasClosed(id)) {
                try {
                    api.send.invoke(null, id, """{"@type":"close"}""")
                    hub.awaitClosed(id, CLOSE_WAIT_MS)
                } catch (e: Exception) {
                    // Already gone.
                }
            }
            hub.remove(id)
        }
    }
}

/**
 * The one thread that receives for every client. [receive] blocks for a short while and returns the next string, or null
 * when there was none. A throw is waited out and tried again; a loop that cannot receive at all [onGiveUp]s, and the
 * next client that is added starts it again, so one bad moment of the library does not silence Telegram until the app restarts.
 */
internal class TdHub(
    private val receive: () -> String?,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val onGiveUp: () -> Unit = {},
) {
    private val lock = Any()
    private val wires = HashMap<Int, TdWire>()
    private var thread: Thread? = null
    /** Counted down when TDLib says the client has closed. */
    private val ends = HashMap<Int, CountDownLatch>()

    private fun end(id: Int) = synchronized(lock) { ends.getOrPut(id) { CountDownLatch(1) } }

    fun hasClosed(id: Int): Boolean = end(id).count == 0L

    /** Waits for the client's last update. False when it did not come in time. Never on the receive thread. */
    fun awaitClosed(id: Int, timeoutMS: Long): Boolean {
        if (Thread.currentThread() === synchronized(lock) { thread }) return false
        return end(id).await(timeoutMS, TimeUnit.MILLISECONDS)
    }

    fun add(id: Int, wire: TdWire) = synchronized(lock) {
        wires[id] = wire
        if (thread == null) {
            thread = Thread({ loop() }, "tdlib-receive").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun remove(id: Int) = synchronized(lock) { wires.remove(id) }

    private fun loop() {
        var failures = 0
        while (true) {
            synchronized(lock) {
                if (wires.isEmpty()) {
                    thread = null
                    return
                }
            }
            val text = try {
                receive().also { failures = 0 }
            } catch (e: Throwable) {
                if (++failures >= GIVE_UP_AFTER) {
                    synchronized(lock) { thread = null }
                    onGiveUp()
                    return
                }
                pause(minOf(failures * 100L, 2000L))
                null
            } ?: continue
            try {
                val json = JSONObject(text)
                val id = json.optInt("@client_id", -1)
                val wire = synchronized(lock) { wires[id] }
                // Marked before it is handed on: whoever hears of it closes the client, and must not wait for it again.
                if (json.optJSONObject("authorization_state")?.optString("@type") == "authorizationStateClosed" &&
                    json.optString("@type") == "updateAuthorizationState"
                ) {
                    end(id).countDown()
                    remove(id)
                }
                wire?.receiver?.invoke(text)
            } catch (e: Exception) {
                // Dropped: it may hold message text.
            }
        }
    }

    private companion object {
        const val GIVE_UP_AFTER = 20
    }
}
