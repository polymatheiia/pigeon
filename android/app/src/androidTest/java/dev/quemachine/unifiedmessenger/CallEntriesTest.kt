package dev.quemachine.unifiedmessenger

import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A call in a thread: what the engine and TDLib say of it, the words it shows, and the row that draws it. */
class CallEntriesTest {
    @get:Rule val permission = notifications()

    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        pageSize = 50
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello", now - 600_000)
        add("c1", "m2", "Missed video call", now - 500_000, call = CallEntry(video = true, state = CallState.MISSED))
        add("c1", "m3", "Audio call (1:05)", now - 400_000, fromMe = true, status = "sent", call = CallEntry(video = false, state = CallState.ENDED, durationMS = 65_000))
        add("c1", "m4", "Incoming call. Use the WhatsApp app to answer.", now - 300_000, call = CallEntry(video = false, state = CallState.ONGOING))
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    @Test
    fun theWordsOfACallSayWhatHappenedAndWhichKindItWas() {
        fun label(call: CallEntry, mine: Boolean = false) = CallLines.label(call, mine)
        assertEquals("Missed voice call", label(CallEntry(false, CallState.MISSED)))
        assertEquals("Missed video call", label(CallEntry(true, CallState.MISSED)))
        assertEquals("Incoming voice call", label(CallEntry(false, CallState.ONGOING)))
        assertEquals("Voice call", label(CallEntry(false, CallState.ONGOING), mine = true))
        assertEquals("Declined video call", label(CallEntry(true, CallState.DECLINED)))
        assertEquals("Cancelled voice call", label(CallEntry(false, CallState.CANCELLED), mine = true))
        assertEquals("Incoming voice call, 1:05", label(CallEntry(false, CallState.ENDED, 65_000)))
        assertEquals("Outgoing video call, 1:02:03", label(CallEntry(true, CallState.ENDED, 3_723_000), mine = true))
        assertEquals("Incoming voice call", label(CallEntry(false, CallState.ENDED, 0)))
        assertEquals("Group video call started", label(CallEntry(true, CallState.ONGOING, group = true)))
        assertEquals("Missed group voice call", label(CallEntry(false, CallState.MISSED, group = true)))
        assertEquals("Group voice call, 12:03", label(CallEntry(false, CallState.ENDED, 723_000, group = true)))
    }

    @Test
    fun theEngineSaysMissedIncomingAndHowLong() {
        val json = """[
            {"id":"a","senderName":"Bob","body":"Missed video call","status":"","timestampMS":1,"fromMe":false,"call":{"video":true,"missed":true}},
            {"id":"b","senderName":"Bob","body":"Audio call (1:05)","status":"","timestampMS":2,"fromMe":false,"call":{"durationMS":65000}},
            {"id":"c","senderName":"Bob","body":"Incoming call","status":"","timestampMS":3,"fromMe":false,"call":{"incoming":true}},
            {"id":"d","senderName":"Bob","body":"hi","status":"","timestampMS":4,"fromMe":false}]"""
        val calls = parseMessages(json).map { it.call }
        assertEquals(CallEntry(true, CallState.MISSED), calls[0])
        assertEquals(CallEntry(false, CallState.ENDED, 65_000), calls[1])
        assertEquals(CallEntry(false, CallState.ONGOING), calls[2])
        assertNull(calls[3])
    }

    @Test
    fun telegramCallsAreReadFromTheirMessages() {
        fun call(reason: String, video: Boolean = false, seconds: Int = 0, outgoing: Boolean = false) =
            tgCall(obj("messageCall", "is_video" to video, "discard_reason" to obj(reason), "duration" to seconds), outgoing)
        assertEquals(CallEntry(false, CallState.MISSED), call("callDiscardReasonMissed"))
        assertEquals(CallEntry(false, CallState.CANCELLED), call("callDiscardReasonMissed", outgoing = true))
        assertEquals(CallEntry(true, CallState.DECLINED), call("callDiscardReasonDeclined", video = true))
        assertEquals(CallEntry(false, CallState.ENDED, 75_000), call("callDiscardReasonHungUp", seconds = 75))
        assertEquals(CallEntry(false, CallState.ENDED, 9_000), call("callDiscardReasonDisconnected", seconds = 9))
        assertEquals(CallEntry(false, CallState.ENDED), call("callDiscardReasonEmpty"))

        assertEquals(
            CallEntry(true, CallState.ONGOING, group = true),
            tgCall(obj("messageGroupCall", "is_active" to true, "is_video" to true, "was_missed" to false, "duration" to 0), false),
        )
        assertEquals(
            CallEntry(false, CallState.MISSED, group = true),
            tgCall(obj("messageGroupCall", "is_active" to false, "is_video" to false, "was_missed" to true, "duration" to 0), false),
        )
        assertEquals(CallEntry(false, CallState.ONGOING, group = true), tgCall(obj("messageVideoChatStarted", "group_call_id" to 5), false))
        assertEquals(CallEntry(false, CallState.ENDED, 60_000, group = true), tgCall(obj("messageVideoChatEnded", "duration" to 60), false))
        assertNull(tgCall(FakeTd.textContent("hi"), false))
        assertNull(tgCall(null, false))
    }

    @Test
    fun aTelegramCallShowsInThePreviewAndInTheMessage() {
        val missed = obj("messageCall", "is_video" to true, "discard_reason" to obj("callDiscardReasonMissed"), "duration" to 0)
        assertEquals("Missed video call", previewOf(missed))
        assertEquals("Cancelled video call", previewOf(missed, outgoing = true))
        val message = tgMessage(FakeTd.message(1, 5, "", content = missed), "Alice")
        assertEquals(CallEntry(true, CallState.MISSED), message.call)
        assertEquals("Missed video call", message.body)
    }

    @Test
    fun aCallRowShowsItsWordsAndANonColourMarkerBesideThem() {
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use { screen ->
            fun body(text: String): TextView {
                var found: TextView? = null
                eventually {
                    screen.onActivity { activity ->
                        val list = activity.findViewById<ListView>(R.id.messages)
                        found = (0 until list.childCount).map { list.getChildAt(it).findViewById<TextView>(R.id.body) }.firstOrNull { it.text == text }
                    }
                    check(found != null) { "no row for $text" }
                }
                return found!!
            }
            val missed = body("Missed video call")
            assertNotNull("a call has an icon beside its words", missed.compoundDrawablesRelative[0])
            assertEquals("Outgoing voice call, 1:05", body("Outgoing voice call, 1:05").text)
            assertEquals("Incoming voice call", body("Incoming voice call").text)
            assertNull("plain text has no icon", body("hello").compoundDrawablesRelative[0])
        }
        assertTrue(true)
    }
}
