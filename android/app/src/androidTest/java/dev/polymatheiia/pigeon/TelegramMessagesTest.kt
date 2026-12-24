package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.FakeTd.Companion.authState
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroup
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupChatID
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupType
import dev.polymatheiia.pigeon.FakeTd.Companion.chat
import dev.polymatheiia.pigeon.FakeTd.Companion.message
import dev.polymatheiia.pigeon.FakeTd.Companion.privateType
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroup
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroupChatID
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroupType
import dev.polymatheiia.pigeon.FakeTd.Companion.user
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** What TelegramSource does with a chat's messages: reading, paging, sending, reading receipts. */
class TelegramMessagesTest {
    private val dir = File(context.cacheDir, "telegram-messages-test")
    private val key = ByteArray(32) { (it * 7 + 1).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val sessions = mutableListOf<TelegramSession>()
    private val sources = mutableListOf<TelegramSource>()
    private val fakes = mutableListOf<FakeTd>()

    private class World(val td: FakeTd, val session: TelegramSession, val source: TelegramSource)

    @Before
    fun clean() {
        dir.deleteRecursively()
    }

    @After
    fun close() {
        sources.forEach { it.close() }
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        dir.deleteRecursively()
    }

    private val me = 42L
    private val alice = user(1, "Alice", "A", contact = true)
    private val bob = user(2, "Bob", "B", contact = true)
    private val stranger = user(5, "Stranger", contact = false)
    private val people = listOf(alice, bob, user(me, "Me"), stranger)
    private val team = basicGroupChatID(5)

    /** A message of [chat], numbered [id], that the other side wrote unless [outgoing]. */
    private fun said(chat: Long, id: Long, text: String = "hi $id", outgoing: Boolean = false, from: Long = chat, date: Int = 1_700_000_000) =
        message(chat, id, text, from = if (outgoing) me else from, outgoing = outgoing, date = date)

    private fun aliceChat(unread: Int = 0, last: JSONObject? = said(1, 10)) = chat(1, privateType(1), "Alice A", unread, last)

    private fun start(
        chats: List<JSONObject> = listOf(aliceChat(), chat(team, basicGroupType(5), "Team", last = said(team, 20, from = 2))),
        entities: List<JSONObject> = people + basicGroup(5),
        sendWaitMS: Long = 2000,
        sending: Boolean = true,
        script: FakeTd.() -> Unit = {},
    ): World {
        val td = FakeTd {
            scriptReady(me)
            scriptChats(chats, entities)
            if (sending) scriptSending(me)
            script()
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context, sendWaitMS = sendWaitMS).also { sources += it }
        source.emit = { events += it }
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(chats.size, source.chats().size) }
        return World(td, session, source)
    }

    private fun World.history(chat: Long, vararg messages: JSONObject) {
        td.history[chat] = messages.sortedByDescending { it.getLong("id") }
    }

    private fun events(type: String) = events.map(::parseEvent).filter { it.type == type }

    @Test
    fun newestPageIsOldestFirst() {
        val w = start()
        w.history(1, said(1, 11, "second"), said(1, 10, "first", date = 1_699_999_000), said(1, 12, "mine", outgoing = true))
        val page = w.source.messages("1", 0)
        assertEquals(listOf("1:10", "1:11", "1:12"), page.map { it.id })
        assertEquals(listOf("first", "second", "mine"), page.map { it.body })
        assertEquals(listOf(false, false, true), page.map { it.fromMe })
        assertEquals(listOf("", "", "sent"), page.map { it.status })
        assertEquals(1_699_999_000_000L, page[0].timestampMS)
        // The phone's own copy only: no request for the network.
        assertTrue(w.td.requests("getChatHistory").filter { it.getLong("chat_id") == 1L }.all { it.getBoolean("only_local") })
    }

    @Test
    fun callsAreEntriesOfTheThreadAndTheListShowsTheLastOne() {
        val missed = obj("messageCall", "is_video" to true, "discard_reason" to obj("callDiscardReasonMissed"), "duration" to 0)
        val ended = obj("messageCall", "is_video" to false, "discard_reason" to obj("callDiscardReasonHungUp"), "duration" to 125)
        val w = start(chats = listOf(aliceChat(last = message(1, 12, "", content = ended, outgoing = true, from = me)), chat(team, basicGroupType(5), "Team", last = said(team, 20, from = 2))))
        w.history(
            1, said(1, 10, "hello"), message(1, 11, "", content = missed),
            message(1, 12, "", content = ended, outgoing = true, from = me),
        )
        val page = w.source.messages("1", 0)
        assertEquals(listOf(null, CallEntry(true, CallState.MISSED), CallEntry(false, CallState.ENDED, 125_000)), page.map { it.call })
        assertEquals(listOf("hello", "Missed video call", "Outgoing voice call, 2:05"), page.map { it.body })
        assertEquals("Outgoing voice call, 2:05", w.source.chats().first { it.key.id == "1" }.preview)
    }

    @Test
    fun aPageHoldsFiftyAndPagingGoesBackFromTheOldest() {
        val w = start()
        w.history(1, *(1L..120L).map { said(1, it) }.toTypedArray())
        val newest = w.source.messages("1", 0)
        assertEquals((71L..120L).map { "1:$it" }, newest.map { it.id })
        val older = w.source.messages("1", newest.first().timestampMS, newest.first().id)
        assertEquals((21L..70L).map { "1:$it" }, older.map { it.id })
        val oldest = w.source.messages("1", older.first().timestampMS, older.first().id)
        assertEquals((1L..20L).map { "1:$it" }, oldest.map { it.id })
        assertTrue(w.source.messages("1", oldest.first().timestampMS, oldest.first().id).isEmpty())
    }

    @Test
    fun pagingBeforeIdSkipsNothingStampedAlike() {
        val w = start()
        // Three messages with the same date: the id tells them apart.
        w.history(1, said(1, 3, "c"), said(1, 2, "b"), said(1, 1, "a"))
        val before = w.source.messages("1", 1_700_000_000_000L, "1:3")
        assertEquals(listOf("a", "b"), before.map { it.body })
        assertEquals(listOf("a"), w.source.messages("1", 1_700_000_000_000L, "1:2").map { it.body })
        // The message the page starts from is never in it.
        assertFalse(before.any { it.id == "1:3" })
    }

    @Test
    fun anotherChatsMessageIdIsRefused() {
        val w = start()
        assertThrows(IllegalArgumentException::class.java) { w.source.messages("1", 5, "2:3") }
        assertThrows(IllegalArgumentException::class.java) { w.source.messages("1", 5, "garbage") }
        assertThrows(IllegalArgumentException::class.java) { w.source.messages("nope", 0) }
    }

    @Test
    fun loadOlderAsksTheNetworkOnlyPastLocal() {
        val w = start()
        w.history(1, said(1, 62), said(1, 61))
        w.td.remote[1] = (1L..60L).map { said(1, it) }
        val newest = w.source.messages("1", 0)
        assertEquals(listOf("1:61", "1:62"), newest.map { it.id })
        assertTrue(w.source.messages("1", newest.first().timestampMS, newest.first().id).isEmpty())
        assertEquals(0, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") && it.getLong("chat_id") == 1L })

        assertFalse(w.source.loadOlder("1"))
        val asked = w.td.requests("getChatHistory").filter { !it.getBoolean("only_local") && it.getLong("chat_id") == 1L }
        assertEquals(1, asked.size)
        assertEquals(61L, asked[0].getLong("from_message_id"))
        // What came is on the phone now.
        val more = w.source.messages("1", newest.first().timestampMS, newest.first().id)
        assertEquals((11L..60L).map { "1:$it" }, more.map { it.id })
    }

    @Test
    fun loadOlderRetriesAShortAnswer() {
        val w = start()
        w.history(1, said(1, 100))
        w.source.messages("1", 0)
        var asked = 0
        w.td.on("getChatHistory") { request ->
            asked++
            // The first answers are short, as TDLib's are while it is still fetching.
            val from = request.getLong("from_message_id")
            val page = if (asked < 3) listOf(said(1, from - 1)) else (1L..from - 1).map { said(1, it) }.reversed().take(request.getInt("limit"))
            obj("messages", "total_count" to page.size, "messages" to page)
        }
        assertFalse(w.source.loadOlder("1"))
        assertEquals(3, asked)
    }

    @Test
    fun loadOlderGivesUpAfterThreeShortAnswers() {
        val w = start()
        w.history(1, said(1, 100))
        w.source.messages("1", 0)
        var asked = 0
        w.td.on("getChatHistory") { request ->
            asked++
            val page = listOf(said(1, request.getLong("from_message_id") - 1))
            obj("messages", "total_count" to 1, "messages" to page)
        }
        assertFalse(w.source.loadOlder("1"))
        assertEquals(3, asked)
    }

    @Test
    fun loadOlderTrueWhenNothingOlder() {
        val w = start()
        w.history(1, said(1, 30))
        w.source.messages("1", 0)
        assertFalse(w.source.nothingOlder("1"))
        assertTrue(w.source.loadOlder("1"))
        assertTrue("it is remembered", w.source.nothingOlder("1"))
        assertFalse(w.source.nothingOlder("2"))
        assertEquals(1, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") && it.getLong("chat_id") == 1L })
    }

    @Test
    fun theFirstTimeAThreadIsShownTheNetworkIsAskedOnceAndTheChatIsOpened() {
        val w = start()
        w.source.foreground(true)
        w.history(1, said(1, 30))
        w.td.remote[1] = (1L..29L).map { said(1, it) }
        w.source.messages("1", 0)
        eventually { assertEquals(1, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") && it.getLong("chat_id") == 1L }) }
        assertEquals(30, w.td.requests("getChatHistory").first { !it.getBoolean("only_local") }.getInt("limit"))
        assertEquals(listOf(1L), w.td.requests("openChat").map { it.getLong("chat_id") })
        // It says so, so that the screen shows what came.
        eventually { assertTrue(events("message").any { it.key.id == "1" && !it.notify }) }
        w.source.messages("1", 0)
        w.source.messages("1", 0)
        settle(w.td, w.source)
        assertEquals(1, w.td.requests("getChatHistory").count { !it.getBoolean("only_local") && it.getLong("chat_id") == 1L })
        assertEquals(1, w.td.requests("openChat").size)
    }

    @Test
    fun leavingTheAppClosesTheChatAndAnotherThreadClosesTheLast() {
        val w = start()
        w.source.messages("1", 0)
        assertEquals(0, w.td.requests("openChat").size)
        w.source.foreground(true)
        w.source.messages("1", 0)
        w.source.messages("1", 0)
        w.source.messages(team.toString(), 0)
        eventually {
            assertEquals(listOf(1L, team), w.td.requests("openChat").map { it.getLong("chat_id") })
            assertEquals(listOf(1L), w.td.requests("closeChat").map { it.getLong("chat_id") })
        }
        w.source.foreground(false)
        eventually { assertEquals(listOf(1L, team), w.td.requests("closeChat").map { it.getLong("chat_id") }) }
        // A read in the background (a notification looks at the chat) opens nothing.
        w.source.messages("1", 0)
        settle(w.td, w.source)
        assertEquals(2, w.td.requests("openChat").size)
    }

    @Test
    fun senderNamesInGroups() {
        val w = start()
        w.history(team, said(team, 3, "from bob", from = 2), said(team, 2, "from stranger", from = 5), said(team, 1, "from unknown", from = 77))
        w.td.users[77] = user(77, "Late", "Comer")
        val page = w.source.messages(team.toString(), 0)
        assertEquals(listOf("Late Comer", "Stranger", "Bob B"), page.map { it.senderName })
        // A user not heard of is asked for once.
        w.source.messages(team.toString(), 0)
        assertEquals(listOf(77L), w.td.requests("getUser").map { it.getLong("user_id") })
    }

    @Test
    fun aSlowUserLookupDoesNotHoldTheMessagesBackAndTheNameComesWithAnEvent() {
        val w = start()
        w.history(team, said(team, 1, "from unknown", from = 77))
        val release = java.util.concurrent.CountDownLatch(1)
        w.td.onAsync("getUser") { _, reply -> Thread { release.await(); reply(user(77, "Late", "Comer")) }.start() }
        val began = System.nanoTime()
        val page = w.source.messages(team.toString(), 0)
        assertTrue("messages() waited ${(System.nanoTime() - began) / 1_000_000} ms", System.nanoTime() - began < 3_000_000_000L)
        assertEquals(listOf(""), page.map { it.senderName })
        // The lookup goes on, and the screen is told when it has the name.
        events.clear()
        release.countDown()
        eventually { assertTrue(events("chat").any { it.key.id == team.toString() }) }
        assertEquals(listOf("Late Comer"), w.source.messages(team.toString(), 0).map { it.senderName })
        assertEquals(1, w.td.requests("getUser").size)
    }

    /** Reads share one thread: after one wait for a name has run out, the next unknown sender is not waited for again. */
    @Test
    fun twoSlowLookupsCostOneWaitNotTwo() {
        val w = start()
        w.history(team, said(team, 2, "from unknown", from = 78), said(team, 1, "from unknown", from = 77))
        val release = java.util.concurrent.CountDownLatch(1)
        w.td.onAsync("getUser") { _, reply -> Thread { release.await(); reply(user(77, "Late", "Comer")) }.start() }
        val began = System.nanoTime()
        w.source.messages(team.toString(), 0)
        val took = (System.nanoTime() - began) / 1_000_000
        release.countDown()
        assertTrue("two unknown senders took $took ms", took < 1_700)
    }

    @Test
    fun senderNameOfAChatWhenNoUserWroteIt() {
        val w = start()
        val anonymous = said(team, 1).put("sender_id", obj("messageSenderChat", "chat_id" to team))
        w.history(team, anonymous)
        assertEquals(listOf("Team"), w.source.messages(team.toString(), 0).map { it.senderName })
    }

    @Test
    fun otherContentIsALabel() {
        val w = start()
        w.history(1, said(1, 2, "").put("content", obj("messageContact")), said(1, 1, "").put("content", obj("messagePoll")))
        assertEquals(listOf("Message", "Message"), w.source.messages("1", 0).map { it.body })
    }

    @Test
    fun sendWaitsForTheOutcomeAndReturnsFinalId() {
        val w = start(script = { scriptSending(me, delayMS = 100) })
        w.history(1, said(1, 10))
        val id = w.source.send("1", "hello")
        val sent = w.td.requests("sendMessage").single()
        assertEquals(1L, sent.getLong("chat_id"))
        assertEquals("hello", sent.getJSONObject("input_message_content").getJSONObject("text").getString("text"))
        assertFalse(sent.getJSONObject("input_message_content").getBoolean("clear_draft"))
        // The temporary number is replaced by the server's: one row, sent.
        assertTrue(id, id.startsWith("1:5"))
        val page = w.source.messages("1", 0)
        assertEquals(listOf("1:10", id), page.map { it.id })
        assertEquals("sent", page.last().status)
        assertEquals("hello", page.last().body)
        eventually {
            assertTrue(events("send_status").any { it.key.id == "1" && it.messageID == id && it.status == "sent" })
            assertTrue(events("message").any { it.key.id == "1" && it.messageID == id && !it.notify })
        }
    }

    @Test
    fun failedSendShowsFailedAndRetryResendsOnce() {
        val w = start(script = { scriptSending(me, fails = { it == 1 }) })
        val failed = w.source.send("1", "hello")
        val shown = w.source.messages("1", 0).single { it.id == failed }
        assertEquals("failed", shown.status)
        assertTrue(shown.fromMe)
        // A send is never retried on its own.
        settle(w.td, w.source)
        assertEquals(1, w.td.requests("sendMessage").size)
        assertEquals(0, w.td.requests("resendMessages").size)

        val again = w.source.retry(failed)
        assertEquals(1, w.td.requests("resendMessages").size)
        assertEquals(listOf(failed.substringAfter(':').toLong()), w.td.requests("resendMessages").single().getJSONArray("message_ids").let { listOf(it.getLong(0)) })
        val page = w.source.messages("1", 0)
        assertEquals(listOf(again), page.map { it.id })
        assertEquals("sent", page.single().status)
        // The old one is gone: a second retry is refused and sends nothing.
        val error = assertThrows(IllegalStateException::class.java) { w.source.retry(failed) }
        assertEquals("Not a failed message", error.message)
        assertEquals(1, w.td.requests("resendMessages").size)
    }

    @Test
    fun retryRefusesASentMessage() {
        val w = start()
        val id = w.source.send("1", "hello")
        assertEquals("Not a failed message", assertThrows(IllegalStateException::class.java) { w.source.retry(id) }.message)
        assertEquals("Not a failed message", assertThrows(IllegalStateException::class.java) { w.source.retry("1:99999") }.message)
        assertThrows(IllegalArgumentException::class.java) { w.source.retry("garbage") }
        assertEquals(0, w.td.requests("resendMessages").size)
    }

    @Test
    fun slowSendReturnsPending() {
        val w = start(sendWaitMS = 100, script = { scriptSending(me, delayMS = 400) })
        val id = w.source.send("1", "slow")
        // Still pending when the wait ran out, under its temporary number.
        assertTrue(id, id.startsWith("1:1000"))
        assertEquals("pending", w.source.messages("1", 0).single { it.id == id }.status)
        // Later the list shows it once, sent.
        eventually {
            val page = w.source.messages("1", 0)
            assertEquals(1, page.size)
            assertEquals("sent", page.single().status)
            assertTrue(page.single().id != id)
        }
        eventually { assertTrue(events("send_status").any { it.status == "sent" }) }
    }

    @Test
    fun anOutcomeBeforeTheAnswerIsNotMissed() {
        val w = start(sendWaitMS = 3000, script = { scriptSending(me) })
        // scriptSending with no delay queues the outcome right behind the answer.
        repeat(5) { assertTrue(w.source.send("1", "again $it").startsWith("1:5")) }
    }

    @Test
    fun forumRefusesSend() {
        val forum = supergroupChatID(9)
        val w = start(
            listOf(chat(forum, supergroupType(9), "Topics", last = said(forum, 3, from = 2))),
            people + supergroup(9, forum = true),
        )
        val error = assertThrows(IllegalStateException::class.java) { w.source.send(forum.toString(), "hello") }
        assertEquals("Topics are not supported yet. Reply in the official Telegram app.", error.message)
        assertEquals(0, w.td.requests("sendMessage").size)
        // It can be read.
        w.history(forum, said(forum, 3, from = 2))
        assertEquals(1, w.source.messages(forum.toString(), 0).size)
    }

    @Test
    fun aRequestIsNotWrittenTo() {
        val w = start(listOf(chat(5, privateType(5), "Stranger", unread = 1, last = said(5, 3))))
        eventually { assertTrue(w.source.chats().single().request) }
        assertEquals("Accept the request before replying", assertThrows(IllegalStateException::class.java) { w.source.send("5", "hello") }.message)
        assertEquals(0, w.td.requests("sendMessage").size)
    }

    @Test
    fun anUnknownChatAndAStoppedSessionAreRefused() {
        val w = start()
        assertThrows(IllegalStateException::class.java) { w.source.send("777", "hello") }
        assertEquals(0, w.td.requests("sendMessage").size)
        w.td.update(authState("authorizationStateLoggingOut"))
        eventually { assertEquals(TgAuth.ENDED, w.session.auth.auth) }
        val error = assertThrows(IllegalStateException::class.java) { w.source.send("1", "hello") }
        assertTrue(error.message, error.message!!.startsWith("Telegram stopped"))
        assertEquals(0, w.td.requests("sendMessage").size)
    }

    @Test
    fun markReadViewsNewestAndClearsUnread() {
        val w = start(listOf(aliceChat(unread = 3, last = said(1, 12)), chat(team, basicGroupType(5), "Team", unread = 0, last = said(team, 20))))
        eventually { assertTrue(w.source.chats().first { it.key.id == "1" }.unread) }
        events.clear()
        w.source.markRead("1")
        val view = w.td.requests("viewMessages").single()
        assertEquals(1L, view.getLong("chat_id"))
        assertEquals(12L, view.getJSONArray("message_ids").getLong(0))
        assertTrue(view.getBoolean("force_read"))
        // At once, without waiting for TDLib to say so.
        assertFalse(w.source.chats().first { it.key.id == "1" }.unread)
        eventually { assertTrue(events("chat").any { it.key.id == "1" }) }
        // A chat with nothing unread sends nothing.
        w.source.markRead(team.toString())
        w.source.markRead("1")
        assertEquals(1, w.td.requests("viewMessages").size)
    }

    @Test
    fun readingARequestSendsNoReceipt() {
        val w = start(listOf(chat(5, privateType(5), "Stranger", unread = 1, last = said(5, 3))))
        eventually { assertTrue(w.source.chats().single().request) }
        w.source.markRead("5")
        assertEquals(0, w.td.requests("viewMessages").size)
        assertTrue(w.source.chats().single().unread)
    }

    @Test
    fun readingElsewhereClearsUnreadAndSaysSo() {
        val w = start(listOf(aliceChat(unread = 2)))
        eventually { assertTrue(w.source.chats().single().unread) }
        events.clear()
        w.td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 10, "unread_count" to 0))
        eventually { assertFalse(w.source.chats().single().unread) }
        eventually { assertTrue(events("read").any { it.key == ChatKey("telegram", "1") }) }
        // Nothing was marked here for it.
        assertEquals(0, w.td.requests("viewMessages").size)
    }

    @Test
    fun openingAChatReadsNothingByItself() {
        val w = start(listOf(aliceChat(unread = 2)))
        w.source.foreground(true)
        w.history(1, said(1, 10))
        w.source.messages("1", 0)
        w.source.loadOlder("1")
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("viewMessages").size)
        assertTrue(w.source.chats().single().unread)
    }

    @Test
    fun markReadWorksWhileEnded() {
        val w = start(listOf(aliceChat(unread = 1, last = said(1, 12))))
        eventually { assertTrue(w.source.chats().single().unread) }
        w.td.update(authState("authorizationStateLoggingOut"))
        eventually { assertEquals(TgAuth.ENDED, w.session.auth.auth) }
        // The mark here clears; the request goes to TDLib while it still answers.
        w.source.markRead("1")
        assertFalse(w.source.chats().single().unread)
        assertEquals(1, w.td.requests("viewMessages").size)
    }

    @Test
    fun onlineIsSetOnlyThroughForeground() {
        val w = start()
        settle(w.td, w.source)
        val before = w.td.requests("setOption").map { it.getJSONObject("value").getBoolean("value") }
        assertTrue(before.none { it })
        w.source.foreground(true)
        w.source.foreground(false)
        eventually {
            val states = w.td.requests("setOption").map { it.getJSONObject("value").getBoolean("value") }
            assertEquals(before + listOf(true, false), states)
        }
    }

    private fun newMessage(message: JSONObject) = obj("updateNewMessage", "message" to message)

    /** The flag the notifier relies on: only a new incoming message in a listed chat that is no request says notify. */
    @Test
    fun theNotifyFlagIsTrueOnlyForNewIncomingMessagesInListedChats() {
        val w = start(
            listOf(
                aliceChat(),
                chat(5, privateType(5), "Stranger", unread = 1, last = said(5, 3)),
            ),
        )
        eventually { assertTrue(w.source.chats().first { it.key.id == "5" }.request) }
        w.td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 20, "unread_count" to 0))
        eventually { assertFalse(w.source.chats().first { it.key.id == "1" }.unread) }
        events.clear()
        w.td.update(newMessage(said(1, 15, "already read")))
        w.td.update(newMessage(said(1, 21, "new")))
        w.td.update(newMessage(said(1, 22, "mine", outgoing = true)))
        w.td.update(newMessage(said(5, 9, "from a stranger")))
        w.td.update(newMessage(said(777, 9, "in a chat nobody lists", from = 777)))
        eventually { assertEquals(5, events("message").size) }
        val flags = events("message").map { it.key.id + ":" + it.messageID + ":" + it.notify }
        assertEquals(
            listOf("1:1:15:false", "1:1:21:true", "1:1:22:false", "5:5:9:false", "777:777:9:false"),
            flags,
        )
        // The chat is unread from the first update, whatever order TDLib sends its count in.
        assertTrue(w.source.chats().first { it.key.id == "1" }.unread)
    }
}
