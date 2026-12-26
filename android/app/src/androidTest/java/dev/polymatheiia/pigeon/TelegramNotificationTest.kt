package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import dev.polymatheiia.pigeon.FakeTd.Companion.authState
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroup
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupChatID
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupType
import dev.polymatheiia.pigeon.FakeTd.Companion.chat
import dev.polymatheiia.pigeon.FakeTd.Companion.message
import dev.polymatheiia.pigeon.FakeTd.Companion.notificationSettings
import dev.polymatheiia.pigeon.FakeTd.Companion.position
import dev.polymatheiia.pigeon.FakeTd.Companion.privateType
import dev.polymatheiia.pigeon.FakeTd.Companion.user
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

private const val ALICE = "um://chat/telegram/1"
private const val DAN = "um://chat/telegram/2"
private const val QUIET = "um://chat/telegram/3"
private const val MESSENGER_ONE = "um://chat/messenger/1"

/** Telegram's messages through the real Engine and Notifier, with TDLib played by FakeTd. */
class TelegramNotificationTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val dir = File(context.cacheDir, "telegram-notification-test")
    private val key = ByteArray(32) { (it * 11 + 5).toByte() }
    private val fake = FakeEngineApi().apply { addChat("1", "Bob Example") }
    private val opened = AtomicInteger()
    private val me = 42L
    private val group = basicGroupChatID(5)
    private val stranger = 9L
    private lateinit var td: FakeTd
    private lateinit var source: TelegramSource
    private lateinit var session: TelegramSession
    private var clock = System.currentTimeMillis() / 1000

    @Before
    fun clean() {
        showTextInNotifications()
        dir.deleteRecursively()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size + summaries()) }
        // Android sheds posts above 5 a second, and counts across tests.
        SystemClock.sleep(1000)
    }

    @After
    fun close() {
        Engine.reset()
        if (this::session.isInitialized) session.close()
        if (this::td.isInitialized) td.close()
        manager.cancelAll()
        dir.deleteRecursively()
    }

    private fun said(chat: Long, id: Long, text: String = "hi $id", from: Long = chat, outgoing: Boolean = false, mention: Boolean = false) =
        message(chat, id, text, from = if (outgoing) me else from, outgoing = outgoing, date = (++clock).toInt(), mention = mention)

    private val people = listOf(
        user(1, "Alice", "A", contact = true),
        user(2, "Dan", "D", contact = true),
        user(3, "Quiet", "Q", contact = true),
        user(me, "Me"),
        user(stranger, "Stranger"),
    )

    private fun chats() = listOf(
        chat(1, privateType(1), "Alice A", last = said(1, 5, outgoing = true)),
        chat(2, privateType(2), "Dan D", last = said(2, 5, outgoing = true)),
        chat(3, privateType(3), "Quiet Q", last = said(3, 5, outgoing = true), settings = notificationSettings(muteFor = 3600, useDefault = false)),
        chat(group, basicGroupType(5), "Book club", last = said(group, 5, from = 2), settings = notificationSettings(muteFor = 3600, useDefault = false)),
        chat(stranger, privateType(stranger), "Stranger", last = said(stranger, 5)),
    )

    /** Telegram beside a Messenger that has its own chat "1", through the engine as the app builds it. */
    private fun start(sending: Boolean = true, script: FakeTd.() -> Unit = {}, ready: Boolean = true) {
        useFake(fake)
        td = FakeTd {
            scriptReady(me)
            scriptChats(chats(), people + basicGroup(5), 100)
            if (sending) scriptSending(me)
            script()
        }
        Engine.extraSources = listOf { emit ->
            session = TelegramSession(dir, key, { opened.incrementAndGet(); td }, 12345, "hash-abc") { emit(it) }
            TelegramSource(session, context, sendWaitMS = 2000).also {
                it.emit = emit
                source = it
            }
        }
        openEngine()
        if (ready) {
            td.update(authState("authorizationStateReady"))
            eventually { assertEquals(5, source.chats().size) }
        }
    }

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun tags() = posted().map { addressOfTag(it.tag) }.sorted()
    private fun summaries() = manager.activeNotifications.count { it.id == Notifier.SUMMARY }
    private fun expect(vararg tags: String) = eventually { assertEquals(tags.sorted(), tags()) }
    private fun shownFor(tag: String) = posted().single { addressOfTag(it.tag) == tag }.notification
    private fun textOf(tag: String) = shownFor(tag).extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    /** A live message, as TDLib sends it: the message, then the chat's newest message, then the unread count. */
    private fun arrives(message: JSONObject, unread: Int = 1, read: Long = 5) {
        val chat = message.getLong("chat_id")
        td.history[chat] = listOf(message) + td.history[chat].orEmpty()
        td.update(obj("updateNewMessage", "message" to message))
        td.update(obj("updateChatLastMessage", "chat_id" to chat, "last_message" to message, "positions" to listOf(position())))
        td.update(obj("updateChatReadInbox", "chat_id" to chat, "last_read_inbox_message_id" to read, "unread_count" to unread))
    }

    /** Events are handled in order, so a post for this one shows that what came before it is done with. */
    private fun canary(): String {
        fake.deliver("1", "canary${clock++}", "canary", 1000)
        expect(MESSENGER_ONE)
        return MESSENGER_ONE
    }

    @Test
    fun incomingMessagePostsSenderAndText() {
        start()
        arrives(said(1, 11, "hello there"))
        expect(ALICE)
        val extras = posted().single().notification.extras
        assertEquals("Alice A", extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("hello there", extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(posted().single().notification.contentIntent.isActivity)
    }

    @Test
    fun theOrderOfTheTwoUpdatesDoesNotMatter() {
        start()
        val message = said(1, 11, "count first")
        td.history[1] = listOf(message)
        // The unread count arrives before the message.
        td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 5, "unread_count" to 1))
        td.update(obj("updateNewMessage", "message" to message))
        td.update(obj("updateChatLastMessage", "chat_id" to 1, "last_message" to message, "positions" to listOf(position())))
        expect(ALICE)
        assertEquals("count first", textOf(ALICE))
    }

    @Test
    fun ownMessageEditAndDeleteDoNotPost() {
        start()
        val mine = said(1, 11, "from my other phone", outgoing = true)
        td.history[1] = listOf(mine)
        td.update(obj("updateNewMessage", "message" to mine))
        td.update(obj("updateMessageContent", "chat_id" to 1, "message_id" to 11, "new_content" to FakeTd.textContent("edited")))
        td.update(obj("updateMessageEdited", "chat_id" to 1, "message_id" to 11, "edit_date" to 1))
        td.update(obj("updateDeleteMessages", "chat_id" to 1, "message_ids" to listOf(11), "is_permanent" to true, "from_cache" to false))
        // An edit and a delete of something someone else said, in a chat with nothing new.
        td.update(obj("updateMessageContent", "chat_id" to 2, "message_id" to 5, "new_content" to FakeTd.textContent("edited")))
        td.update(obj("updateDeleteMessages", "chat_id" to 2, "message_ids" to listOf(5), "is_permanent" to true, "from_cache" to false))
        canary()
        assertEquals(listOf(MESSENGER_ONE), tags())
    }

    @Test
    fun editsAndDeletionsAreSilentEventsForTheThread() {
        start()
        val events = java.util.concurrent.CopyOnWriteArrayList<SourceEvent>()
        Engine.listen { events += it }
        td.update(obj("updateMessageContent", "chat_id" to 1, "message_id" to 11, "new_content" to FakeTd.textContent("edited")))
        td.update(obj("updateDeleteMessages", "chat_id" to 1, "message_ids" to listOf(12, 13), "is_permanent" to true, "from_cache" to false))
        td.update(obj("updateDeleteMessages", "chat_id" to 1, "message_ids" to listOf(14), "is_permanent" to false, "from_cache" to false))
        td.update(obj("updateConnectionState", "state" to obj("connectionStateConnecting")))
        eventually {
            val seen = events.filter { it.type == "message" }
            assertEquals(listOf("1:11", "1:12", "1:13"), seen.map { it.messageID })
            assertTrue(seen.none { it.notify })
            assertEquals(listOf("telegram"), seen.map { it.key.network }.distinct())
        }
        // Nothing carries a text.
        assertTrue(events.none { it.toString().contains("edited") })
    }

    @Test
    fun historyLoadDoesNotPost() {
        start()
        td.history[1] = listOf(said(1, 20))
        td.remote[1] = (1L..19L).map { said(1, it, from = 1) }
        td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 5, "unread_count" to 3))
        source.messages("1", 0)
        source.loadOlder("1")
        canary()
        assertEquals(listOf(MESSENGER_ONE), tags())
    }

    @Test
    fun mutedChatPostsNothing() {
        start()
        arrives(said(3, 11, "quiet please"))
        canary()
        assertEquals(listOf(MESSENGER_ONE), tags())
    }

    @Test
    fun mentionInMutedGroupPosts() {
        start()
        arrives(said(group, 11, "no mention", from = 2))
        canary()
        assertEquals(listOf(MESSENGER_ONE), tags())
        // The count of mentions follows the message in TDLib's own second update.
        arrives(said(group, 12, "hey you", from = 2, mention = true), unread = 2)
        td.update(obj("updateChatUnreadMentionCount", "chat_id" to group, "unread_mention_count" to 1))
        expect(MESSENGER_ONE, "um://chat/telegram/$group")
        assertEquals("hey you", textOf("um://chat/telegram/$group"))
    }

    @Test
    fun requestPostsNothing() {
        start()
        arrives(said(stranger, 11, "do I know you?"))
        canary()
        assertEquals(listOf(MESSENGER_ONE), tags())
    }

    @Test
    fun threadOnScreenPostsNothingThenOneAfterLeaving() {
        start()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("telegram", "1"), "Alice A")).use {
            arrives(said(1, 11, "while you look"))
            shows("while you look")
            arrives(said(2, 11, "meanwhile"))
            expect(DAN)
        }
        arrives(said(1, 12, "after you left"), unread = 1, read = 11)
        expect(ALICE, DAN)
    }

    @Test
    fun readingElsewhereRemovesIt() {
        start()
        arrives(said(1, 11, "hello"))
        arrives(said(2, 11, "hi"))
        expect(ALICE, DAN)
        td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 11, "unread_count" to 0))
        expect(DAN)
    }

    @Test
    fun openingTheThreadReadsItAndTakesTheNotificationAway() {
        start()
        arrives(said(1, 11, "hello"))
        expect(ALICE)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("telegram", "1"), "Alice A")).use {
            expect()
            eventually { assertEquals(11L, td.requests("viewMessages").single().getJSONArray("message_ids").getLong(0)) }
        }
    }

    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single()
        val filled = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence("reply", text) })
        action.actionIntent.send(context, 0, filled)
    }

    @Test
    fun replyGoesToTelegramNotMessenger() {
        start()
        // Chat 1 is Alice's on Telegram and Bob's on Messenger.
        fake.deliver("1", "m1", "from messenger", 1000)
        arrives(said(1, 11, "from telegram"))
        expect(ALICE, MESSENGER_ONE)

        reply(shownFor(ALICE), "ok")

        expect(MESSENGER_ONE)
        eventually { assertEquals("ok", td.requests("sendMessage").single().getJSONObject("input_message_content").getJSONObject("text").getString("text")) }
        assertEquals(1L, td.requests("sendMessage").single().getLong("chat_id"))
        assertTrue(fake.sent.isEmpty())
        assertTrue(fake.markedRead.isEmpty())
        // The reply read Telegram's chat only.
        eventually { assertEquals(1, td.requests("viewMessages").size) }
    }

    @Test
    fun failedReplySaysNotSent() {
        start(script = { scriptSending(me, fails = { true }) })
        arrives(said(1, 11, "are you there?"))
        expect(ALICE)

        reply(shownFor(ALICE), "ok")

        eventually { assertEquals("Not sent: ok", textOf(ALICE)) }
        // Never resent by itself.
        SystemClock.sleep(300)
        assertEquals(1, td.requests("sendMessage").size)
        assertEquals(0, td.requests("resendMessages").size)
        assertEquals(0, td.requests("viewMessages").size)
    }

    private fun stops() = manager.activeNotifications.filter { it.id == Notifier.STATE_NOTIFICATION }

    @Test
    fun telegramStopDoesNotStopMessenger() {
        start()
        td.update(authState("authorizationStateLoggingOut"))
        eventually {
            val stop = stops().single()
            assertEquals("telegram", stop.tag)
            assertEquals(
                "Telegram ended this phone's session. Log in again to continue. Nothing more is sent until then.",
                stop.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
            )
            assertFalse(stop.notification.contentIntent.isBroadcast)
        }
        fake.deliver("1", "m1", "still here", 1000)
        expect(MESSENGER_ONE)
        assertEquals(listOf("telegram"), stops().map { it.tag })
        assertEquals("", Engine.inbox(fake).source("messenger").state().stopped)
    }

    private fun online() = td.requests("setOption")
        .filter { it.optString("name") == "online" }
        .map { it.getJSONObject("value").getBoolean("value") }

    @Test
    fun onlineOnlyWhileAScreenShows() {
        start()
        SystemClock.sleep(300)
        // Opening the engine and receiving a message make nobody online.
        arrives(said(1, 11, "hello"))
        expect(ALICE)
        assertTrue(online().none { it })

        ActivityScenario.launch(ChatListActivity::class.java).use {
            eventually { assertEquals(listOf(true), online()) }
        }
        eventually { assertEquals(listOf(true, false), online()) }
    }

    /** One screen stops listening a moment before the next one starts: that is not leaving the app. */
    @Test
    fun movingBetweenScreensDoesNotFlipOnline() {
        start()
        val first: (SourceEvent) -> Unit = {}
        val second: (SourceEvent) -> Unit = {}
        Engine.listen(first)
        eventually { assertEquals(listOf(true), online()) }
        Engine.unlisten(first)
        SystemClock.sleep(200)
        Engine.listen(second)
        SystemClock.sleep(2000)
        assertEquals(listOf(true), online())
        Engine.unlisten(second)
        eventually { assertEquals(listOf(true, false), online()) }
    }

    @Test
    fun builtInSourcesEmptyWhenUnconfigured() {
        assumeFalse("this build has the api keys", Telegram.configured)
        assertTrue(builtInSources(context).isEmpty())
    }

    @Test
    fun bootTimeStartCreatesSessionWithoutAScreen() {
        start(ready = false)
        // The engine opened as the service opens it, and no screen was shown.
        assertEquals(1, opened.get())
        context.startForegroundService(Intent(context, EngineService::class.java))
        try {
            SystemClock.sleep(500)
            td.update(authState("authorizationStateReady"))
            eventually { assertEquals(5, source.chats().size) }
            assertEquals(1, opened.get())
            assertTrue(online().none { it })
        } finally {
            context.stopService(Intent(context, EngineService::class.java))
        }
    }
}
