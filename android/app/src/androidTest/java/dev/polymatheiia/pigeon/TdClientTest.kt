package dev.polymatheiia.pigeon

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TdClientTest {
    private val fake = FakeTd()
    private val client = TdClient(fake)

    @After
    fun close() {
        client.close()
        fake.close()
    }

    /** Runs a call on its own thread and keeps what it returned or threw. */
    private class Call(client: TdClient, request: JSONObject) {
        @Volatile var result: JSONObject? = null
        @Volatile var failure: Throwable? = null
        private val done = CountDownLatch(1)
        private val thread = thread {
            try {
                result = client.call(request)
            } catch (e: Throwable) {
                failure = e
            }
            done.countDown()
        }

        fun finished(ms: Long = 5000) = done.await(ms, TimeUnit.MILLISECONDS)
    }

    @Test
    fun callReturnsTheMatchingAnswer() {
        val replies = mutableMapOf<String, (JSONObject) -> Unit>()
        fake.onAsync("getChat") { request, reply -> synchronized(replies) { replies["chat" + request.getLong("chat_id")] = reply } }
        val first = Call(client, obj("getChat", "chat_id" to 1))
        val second = Call(client, obj("getChat", "chat_id" to 2))
        eventually { assertEquals(2, synchronized(replies) { replies.size }) }

        // Answered in the reverse order.
        synchronized(replies) {
            replies.getValue("chat2")(obj("chat", "id" to 2))
        }
        assertTrue(second.finished())
        assertEquals(2L, second.result!!.getLong("id"))
        assertFalse(first.finished(100))
        synchronized(replies) {
            replies.getValue("chat1")(obj("chat", "id" to 1))
        }
        assertTrue(first.finished())
        assertEquals(1L, first.result!!.getLong("id"))
        assertEquals("chat", first.result!!.getString("@type"))
    }

    @Test
    fun errorBecomesTdError() {
        fake.on("getMe") { FakeTd.error(420, "FLOOD_WAIT_9") }
        val e = assertThrows(TdError::class.java) { client.call(obj("getMe")) }
        assertEquals(420, e.code)
        assertEquals("FLOOD_WAIT_9", e.message)
    }

    @Test
    fun anUnhandledRequestIsAnError404() {
        val e = assertThrows(TdError::class.java) { client.call(obj("getMe")) }
        assertEquals(404, e.code)
        assertEquals("unhandled getMe", e.message)
    }

    @Test
    fun updatesArriveInOrderBeforeLaterAnswers() {
        fake.on("getMe") { obj("user", "id" to 7) }
        val seen = CopyOnWriteArrayList<String>()
        val done = CountDownLatch(1)
        fake.onUpdate = { seen.add(it.getString("@type") + it.optInt("n")) }

        fake.update(obj("updateOne", "n" to 1))
        fake.update(obj("updateTwo", "n" to 2))
        fake.send(obj("getMe")) {
            seen.add("answer")
            done.countDown()
        }
        fake.update(obj("updateThree", "n" to 3))
        assertTrue(done.await(5, TimeUnit.SECONDS))
        eventually { assertEquals(listOf("updateOne1", "updateTwo2", "answer", "updateThree3"), seen.toList()) }

        // The client hands the same updates on, and a call still gets its answer.
        val handed = CopyOnWriteArrayList<String>()
        client.onUpdate = { handed.add(it.getString("@type")) }
        fake.update(obj("updateFour"))
        assertEquals(7L, client.call(obj("getMe")).getLong("id"))
        eventually { assertEquals(listOf("updateFour"), handed.toList()) }
    }

    @Test
    fun callTimesOut() {
        fake.onAsync("getMe") { _, _ -> }
        val quick = TdClient(fake, 200)
        val started = System.nanoTime()
        val e = assertThrows(IllegalStateException::class.java) { quick.call(obj("getMe")) }
        assertEquals("Telegram did not answer", e.message)
        assertTrue(System.nanoTime() - started < 4_000_000_000L)
    }

    @Test
    fun closeFailsWaitingCalls() {
        fake.onAsync("getMe") { _, _ -> }
        val slow = TdClient(fake, 60_000)
        val a = Call(slow, obj("getMe"))
        val b = Call(slow, obj("getMe"))
        eventually { assertEquals(2, fake.requests.size) }
        assertFalse(a.finished(100))

        slow.close()
        assertTrue(a.finished())
        assertTrue(b.finished())
        assertEquals("Telegram did not answer", a.failure!!.message)
        assertTrue(b.failure is IllegalStateException)

        // A call after the close fails at once too.
        val late = assertThrows(IllegalStateException::class.java) { slow.call(obj("getMe")) }
        assertEquals("Telegram did not answer", late.message)
    }

    @Test
    fun aSlowHandlerAnswersLaterAndTheOthersDoNot() {
        fake.onLater("slow", 300) { obj("ok") }
        fake.on("fast") { obj("ok") }
        val order = CopyOnWriteArrayList<String>()
        val both = CountDownLatch(2)
        fake.send(obj("slow")) { order.add("slow"); both.countDown() }
        fake.send(obj("fast")) { order.add("fast"); both.countDown() }
        assertTrue(both.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("fast", "slow"), order.toList())
    }

    @Test
    fun objPutsTheTypeFirstAndSkipsNulls() {
        val json = obj("sendMessage", "chat_id" to 5L, "reply" to null, "text" to "hi")
        assertEquals("sendMessage", json.getString("@type"))
        assertEquals("""["@type","chat_id","text"]""", json.names().toString())
        assertFalse(json.has("reply"))
    }

    /** What TDLib's JSON interface does: one string in, strings out, the @extra copied into an answer. */
    private class FakeWire : TdWire {
        val sent = CopyOnWriteArrayList<JSONObject>()
        private val out = Executors.newSingleThreadExecutor()
        override var receiver: (String) -> Unit = {}
        var closed = false

        override fun send(json: String) {
            val request = JSONObject(json)
            sent.add(request)
            out.execute {
                // Updates carry the client id and no @extra; answers carry both.
                receiver("""{"@type":"updateOption","name":"a","@client_id":3}""")
                val answer = JSONObject().put("@type", if (request.getString("@type") == "boom") "error" else "ok")
                if (answer.getString("@type") == "error") answer.put("code", 400).put("message", "BAD")
                if (request.has("@extra")) answer.put("@extra", request.get("@extra"))
                answer.put("@client_id", 3)
                receiver(answer.toString())
                receiver("""{"@type":"updateOption","name":"b","@client_id":3}""")
            }
        }

        override fun close() {
            closed = true
            out.shutdown()
        }
    }

    @Test
    fun extraNeverLeaksIntoUpdates() {
        val wire = FakeWire()
        val transport = JsonTransport(wire)
        val updates = CopyOnWriteArrayList<JSONObject>()
        transport.onUpdate = { updates.add(it) }
        val real = TdClient(transport)

        val request = obj("getMe", "x" to 1)
        val answer = real.call(request)
        assertEquals("ok", answer.getString("@type"))
        assertFalse(answer.has("@extra"))
        assertFalse(answer.has("@client_id"))
        // The request that went out had an @extra; the caller's object did not get one.
        assertTrue(wire.sent.single().has("@extra"))
        assertEquals(1, wire.sent.single().getInt("x"))
        assertFalse(request.has("@extra"))

        eventually { assertEquals(2, updates.size) }
        assertEquals(listOf("a", "b"), updates.map { it.getString("name") })
        assertTrue(updates.none { it.has("@extra") || it.has("@client_id") })

        // Each request gets its own @extra, and an error answer is still the matching one.
        val e = assertThrows(TdError::class.java) { real.call(obj("boom")) }
        assertEquals(400, e.code)
        assertNotNull(wire.sent[1].get("@extra"))
        assertTrue(wire.sent[0].get("@extra") != wire.sent[1].get("@extra"))

        // A request nobody waits for does not turn its answer into an update. The error call's own two updates
        // come before and after its answer, so they are waited for first: late, they would be counted below.
        eventually { assertEquals(4, updates.size) }
        updates.clear()
        real.send(obj("setOption"))
        eventually { assertEquals(2, updates.size) }
        assertTrue(updates.all { it.getString("@type") == "updateOption" })

        real.close()
        assertTrue(wire.closed)
    }

    @Test
    fun jsonUnavailableWithoutTheLibrary() {
        assumeFalse("this build has TDLib", TdJson.available())
        val e = assertThrows(IllegalStateException::class.java) { TdJson.open() }
        assertEquals("TDLib is not built into this app", e.message)
    }

    @Test
    fun unconfiguredWithoutApiId() {
        assumeFalse("this build has the api keys", BuildConfig.TELEGRAM_API_ID != 0)
        assertFalse(Telegram.configured)
    }

    private class Receiving : TdWire {
        val got = java.util.concurrent.LinkedBlockingQueue<String>()
        override var receiver: (String) -> Unit = { got.put(it) }
        override fun send(json: String) {}
        override fun close() {}
    }

    @Test
    fun theReceiveLoopSurvivesAThrowAndGoesOnWithTheNextUpdate() {
        val failures = java.util.concurrent.atomic.AtomicInteger()
        val texts = java.util.concurrent.LinkedBlockingQueue<String>().apply { put("""{"@client_id":7,"a":1}""") }
        val hub = TdHub(receive = {
            if (failures.getAndIncrement() < 3) throw IllegalStateException("native hiccup")
            texts.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
        }, pause = {})
        val wire = Receiving()
        hub.add(7, wire)
        assertEquals("""{"@client_id":7,"a":1}""", wire.got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        hub.remove(7)
    }

    @Test
    fun aLoopThatCannotReceiveAtAllStopsAndStartsAgainWithTheNextClient() {
        val fail = java.util.concurrent.atomic.AtomicBoolean(true)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val gaveUp = java.util.concurrent.CountDownLatch(1)
        val hub = TdHub(receive = {
            calls.incrementAndGet()
            if (fail.get()) throw IllegalStateException("gone")
            Thread.sleep(20); null
        }, pause = {}, onGiveUp = { gaveUp.countDown() })
        hub.add(1, Receiving())
        assertTrue(gaveUp.await(5, java.util.concurrent.TimeUnit.SECONDS))
        fail.set(false)
        val before = calls.get()
        hub.add(2, Receiving())
        eventually { assertTrue(calls.get() > before + 1) }
        hub.remove(1); hub.remove(2)
    }
}
