package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationManager
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import dev.quemachine.unifiedmessenger.FakeTd.Companion.chat
import dev.quemachine.unifiedmessenger.FakeTd.Companion.message
import dev.quemachine.unifiedmessenger.FakeTd.Companion.notificationSettings
import dev.quemachine.unifiedmessenger.FakeTd.Companion.ok
import dev.quemachine.unifiedmessenger.FakeTd.Companion.privateType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.user
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/** An incoming Telegram call, through the real Engine and Notifier with TDLib played by FakeTd: it rings, can be declined, and never answered. */
class CallRingTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val dir = File(context.cacheDir, "call-ring-test")
    private val key = ByteArray(32) { (it * 13 + 3).toByte() }
    private val fake = FakeEngineApi().apply { addChat("1", "Bob Example") }
    private val me = 42L
    private val stranger = 9L
    private lateinit var td: FakeTd
    private lateinit var source: TelegramSource
    private lateinit var session: TelegramSession
    private var clock = System.currentTimeMillis() / 1000

    @Before
    fun clean() {
        dir.deleteRecursively()
        manager.cancelAll()
        eventually { assertEquals(0, rings().size) }
    }

    @After
    fun close() {
        Engine.reset()
        if (this::session.isInitialized) session.close()
        if (this::td.isInitialized) td.close()
        manager.cancelAll()
        dir.deleteRecursively()
    }

    private fun said(chat: Long, id: Long) = message(chat, id, "hi $id", from = me, outgoing = true, date = (++clock).toInt())

    private val people = listOf(
        user(1, "Alice", "A", contact = true),
        user(2, "Dan", "D", contact = true),
        user(3, "Quiet", "Q", contact = true),
        user(me, "Me"),
        user(stranger, "Stranger"),
    )

    private fun chats() = listOf(
        chat(1, privateType(1), "Alice A", last = said(1, 5)),
        chat(2, privateType(2), "Dan D", last = said(2, 5)),
        chat(3, privateType(3), "Quiet Q", last = said(3, 5), settings = notificationSettings(muteFor = 3600, useDefault = false)),
        chat(stranger, privateType(stranger), "Stranger", last = message(stranger, 5, "hi", from = stranger, date = (++clock).toInt())),
    )

    private fun start() {
        useFake(fake)
        td = FakeTd {
            scriptReady(me)
            scriptChats(chats(), people, 100)
            on("discardCall") { ok() }
        }
        Engine.extraSources = listOf { emit ->
            session = TelegramSession(dir, key, { td }, 12345, "hash-abc") { emit(it) }
            TelegramSource(session, context, sendWaitMS = 2000).also {
                it.emit = emit
                source = it
            }
        }
        openEngine()
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(4, source.chats().size) }
    }

    private fun call(id: Int, from: Long, state: JSONObject, video: Boolean = false, outgoing: Boolean = false) = obj(
        "updateCall",
        "call" to obj("call", "id" to id, "unique_id" to id.toLong(), "user_id" to from, "is_outgoing" to outgoing, "is_video" to video, "state" to state),
    )

    private fun pending() = obj("callStatePending", "is_created" to true, "is_received" to true)
    private fun discarded() = obj("callStateDiscarded", "reason" to obj("callDiscardReasonHungUp"), "need_rating" to false, "need_debug_information" to false, "need_log" to false)

    private fun rings() = manager.activeNotifications.filter { it.id == Notifier.CALL_NOTIFICATION }

    /** Events are handled in order: a post for this one shows that what came before it is done with. */
    private fun canary() {
        fake.deliver("1", "canary${clock++}", "canary", 1000)
        eventually { assertTrue(manager.activeNotifications.any { it.id == Notifier.CHAT_NOTIFICATION }) }
    }

    @Test
    fun anIncomingCallRingsFullScreenAndOffersOnlyToDecline() {
        start()
        td.update(call(77, 1, pending()))
        eventually { assertEquals(1, rings().size) }
        val posted = rings().single()
        val n = posted.notification
        assertEquals(Notification.CATEGORY_CALL, n.category)
        assertEquals("Alice A", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("voice call"))
        assertNotNull("rings full screen", n.fullScreenIntent)
        assertEquals("Calls", manager.getNotificationChannel(n.channelId).name.toString())
        assertEquals(listOf("Decline"), n.actions.map { it.title.toString() })
        assertTrue(n.flags and Notification.FLAG_INSISTENT != 0)
        assertTrue("the ring is a call: no swipe takes it away, only the call ending or declining", n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        // It is told by its words: the call is Telegram's and a voice one.
        assertFalse(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("video"))
    }

    @Test
    fun aVideoCallSaysSo() {
        start()
        td.update(call(78, 1, pending(), video = true))
        eventually { assertEquals(1, rings().size) }
        assertTrue(rings().single().notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("video call"))
    }

    @Test
    fun decliningSendsDiscardCallForThatCallAndTakesTheRingAway() {
        start()
        td.update(call(77, 1, pending(), video = true))
        eventually { assertEquals(1, rings().size) }
        rings().single().notification.actions.single().actionIntent.send()
        eventually {
            val sent = td.requests("discardCall")
            assertEquals(1, sent.size)
            assertEquals(77, sent.single().getInt("call_id"))
            assertFalse(sent.single().getBoolean("is_disconnected"))
            assertTrue(sent.single().getBoolean("is_video"))
        }
        eventually { assertEquals(0, rings().size) }
    }

    @Test
    fun aCallAnsweredOnAnotherDeviceStopsTheRingWithoutDeclining() {
        start()
        td.update(call(77, 1, pending()))
        eventually { assertEquals(1, rings().size) }
        td.update(call(77, 1, discarded()))
        eventually { assertEquals(0, rings().size) }
        assertTrue(td.requests("discardCall").isEmpty())
    }

    @Test
    fun aMutedSnoozedOrRequestChatDoesNotRingAndAnOutgoingCallNeverDoes() {
        start()
        Engine.call(context, { api -> Engine.inbox(api).snooze(ChatKey("telegram", "2"), System.currentTimeMillis() + 3_600_000) }) {}
        eventually { assertTrue(parseOrganise(fake.organiseState()).snoozed.containsKey(ChatKey("telegram", "2"))) }
        td.update(call(81, 3, pending())) // muted
        td.update(call(82, 2, pending())) // snoozed
        td.update(call(83, stranger, pending())) // a request
        td.update(call(84, 1, pending(), outgoing = true)) // placed by the owner
        td.update(call(85, 555, pending())) // nobody the app lists
        canary()
        assertEquals(emptyList<Int>(), rings().map { it.id })
        assertTrue(td.requests("discardCall").isEmpty())
    }

    @Test
    fun doNotDisturbSilencesTheRingButTheCallStillShowsAndCanBeDeclined() {
        start()
        Engine.notifier!!.calls.silenced = { true }
        td.update(call(77, 1, pending()))
        eventually { assertEquals(1, rings().size) }
        val n = rings().single().notification
        assertNull("no full screen, no sound", n.fullScreenIntent)
        assertEquals("Quiet calls", manager.getNotificationChannel(n.channelId).name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(n.channelId).importance)
        assertNull(manager.getNotificationChannel(n.channelId).sound)
        assertEquals(listOf("Decline"), n.actions.map { it.title.toString() })
    }

    @Test
    fun theRingScreenDeclinesAndClosesWhenTheCallEnds() {
        start()
        td.update(call(77, 1, pending()))
        eventually { assertEquals(1, rings().size) }
        val intent = RingActivity.intent(context, "telegram", "77", "Alice A", false)
        ActivityScenario.launch<RingActivity>(intent).use { screen ->
            var decline: Button? = null
            screen.onActivity { decline = it.findViewById(R.id.ring_decline) }
            assertEquals("Decline", decline!!.text.toString())
            assertEquals(listOf("Decline"), buttonsOf(screen))
            screen.onActivity { it.findViewById<Button>(R.id.ring_decline).performClick() }
            eventually { assertEquals(77, td.requests("discardCall").single().getInt("call_id")) }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, screen.state) }
        }
    }

    @Test
    fun theRingScreenClosesWhenTheCallIsAnsweredElsewhere() {
        start()
        td.update(call(77, 1, pending()))
        eventually { assertEquals(1, rings().size) }
        ActivityScenario.launch<RingActivity>(RingActivity.intent(context, "telegram", "77", "Alice A", false)).use { screen ->
            td.update(call(77, 1, discarded()))
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, screen.state) }
            assertTrue(td.requests("discardCall").isEmpty())
        }
    }

    @Test
    fun aCallThatWasMissedShowsInTheThreadForAMutedChatAndNotifiesForALoudOne() {
        start()
        val missed = obj("messageCall", "is_video" to false, "discard_reason" to obj("callDiscardReasonMissed"), "duration" to 0)
        td.history[3] = listOf(message(3, 20, "", from = 3, content = missed, date = (++clock).toInt()))
        td.update(call(81, 3, pending()))
        td.update(call(81, 3, discarded()))
        val entry = eventually2 { source.messages("3", 0).lastOrNull()?.call }
        assertEquals(CallEntry(false, CallState.MISSED), entry)
        assertEquals(emptyList<Int>(), rings().map { it.id })
    }

    private fun buttonsOf(screen: ActivityScenario<RingActivity>): List<String> {
        val found = mutableListOf<String>()
        screen.onActivity { activity ->
            fun walk(view: android.view.View) {
                if (view is Button) found += view.text.toString()
                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
            walk(activity.findViewById(android.R.id.content))
        }
        return found
    }

    private fun <T : Any> eventually2(read: () -> T?): T {
        var value: T? = null
        eventually { value = read(); check(value != null) { "not yet" } }
        return value!!
    }
}
