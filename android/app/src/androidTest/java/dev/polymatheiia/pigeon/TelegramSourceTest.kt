package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.FakeTd.Companion.authState
import dev.polymatheiia.pigeon.FakeTd.Companion.ok
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroup
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupChatID
import dev.polymatheiia.pigeon.FakeTd.Companion.basicGroupType
import dev.polymatheiia.pigeon.FakeTd.Companion.chat
import dev.polymatheiia.pigeon.FakeTd.Companion.entityUpdate
import dev.polymatheiia.pigeon.FakeTd.Companion.message
import dev.polymatheiia.pigeon.FakeTd.Companion.notificationSettings
import dev.polymatheiia.pigeon.FakeTd.Companion.position
import dev.polymatheiia.pigeon.FakeTd.Companion.privateType
import dev.polymatheiia.pigeon.FakeTd.Companion.scopeSettings
import dev.polymatheiia.pigeon.FakeTd.Companion.secretType
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroup
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroupChatID
import dev.polymatheiia.pigeon.FakeTd.Companion.supergroupType
import dev.polymatheiia.pigeon.FakeTd.Companion.user
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class TelegramSourceTest {
    private val dir = File(context.cacheDir, "telegram-source-test")
    private val key = ByteArray(32) { (it * 5 + 3).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val links = CopyOnWriteArrayList<Pair<String, Boolean>>()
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
    private val bob = user(2, "Bob", "B")
    private val robot = user(3, "Robot", contact = true, bot = true)
    private val myself = user(me, "Me")
    private val people = listOf(alice, bob, robot, myself)

    private fun said(id: Long, text: String = "hi", outgoing: Boolean = false, date: Int = 1_700_000_000) =
        message(id, 10, text, from = if (outgoing) me else id, outgoing = outgoing, date = date)

    private fun aliceChat(unread: Int = 0) = chat(1, privateType(1), "Alice A", unread, said(1))

    private fun bobChat(last: JSONObject = said(2)) = chat(2, privateType(2), "Bob B", last = last)

    private fun start(
        chats: List<JSONObject>,
        entities: List<JSONObject> = people,
        pageSize: Int = 100,
        ready: Boolean = true,
        script: FakeTd.() -> Unit = {},
    ): World {
        val td = FakeTd {
            scriptReady(me)
            scriptChats(chats, entities, pageSize)
            script()
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context) { id, group -> links += id to group }.also { sources += it }
        source.emit = { events += it }
        if (ready) td.update(authState("authorizationStateReady"))
        return World(td, session, source)
    }

    private fun World.chats() = source.chats().associateBy { it.key.id }

    private fun World.chat(id: Long): Chat = eventually { chats().getValue(id.toString()) }

    private fun World.listed(count: Int) = eventually { assertEquals(count, source.chats().count { !it.archived }) }

    private fun chatEvents(id: String) = events.map(::parseEvent).filter { it.type == "chat" && it.key.id == id }

    @Test
    fun listsPeopleGroupsAndSavedMessages() {
        val team = supergroupChatID(7)
        val w = start(
            listOf(
                aliceChat(unread = 2),
                chat(basicGroupChatID(5), basicGroupType(5), "Family", last = said(-5, "dinner at 8", date = 1_700_000_100)),
                chat(team, supergroupType(7), "Team", last = said(team, "ship it", date = 1_700_000_200)),
                chat(me, privateType(me), "Me", last = said(me, "note", outgoing = true)),
            ),
            people + basicGroup(5) + supergroup(7),
        )
        w.listed(4)

        val alice = w.chat(1)
        assertEquals(ChatKey("telegram", "1"), alice.key)
        assertEquals("Alice A", alice.name)
        assertEquals("hi", alice.preview)
        assertEquals(1_700_000_000_000L, alice.lastActivityMS)
        assertFalse(alice.isGroup)
        assertTrue(alice.unread)
        assertEquals("Family", w.chat(basicGroupChatID(5)).name)
        assertTrue(w.chat(basicGroupChatID(5)).isGroup)
        assertEquals("dinner at 8", w.chat(basicGroupChatID(5)).preview)
        assertEquals(1_700_000_100_000L, w.chat(basicGroupChatID(5)).lastActivityMS)
        assertTrue(w.chat(team).isGroup)
        assertEquals("Saved Messages", w.chat(me).name)
        assertFalse(w.chat(me).request)
        assertEquals("Telegram", w.source.label)
        assertEquals("telegram", w.source.network)
        assertEquals(2_000_000_000L, w.source.maxFileBytes)
    }

    @Test
    fun hidesChannelsBotsArchivedAndSecret() {
        val channel = supergroupChatID(8)
        val w = start(
            listOf(
                aliceChat(),
                chat(channel, supergroupType(8, channel = true), "News", last = said(channel)),
                chat(3, privateType(3), "Robot", last = said(3)),
                chat(basicGroupChatID(6), basicGroupType(6), "Old", positions = listOf(position(list = "chatListArchive"))),
                chat(-2_000_000_001L, secretType(1, 1), "Alice secret", last = said(1)),
                chat(basicGroupChatID(9), basicGroupType(9), "Nowhere", positions = emptyList()),
                chat(basicGroupChatID(10), basicGroupType(10), "Removed", positions = listOf(position(order = 0))),
            ),
            people + basicGroup(6) + basicGroup(9) + basicGroup(10) + supergroup(8, channel = true),
        )
        eventually { assertEquals(2, w.td.requests("loadChats").size) }
        w.listed(1)
        settle(w.td, w.source)
        // An archived chat is kept, marked, so that a person's thread still has its messages; lists skip it.
        assertEquals(listOf("1"), w.source.chats().filter { !it.archived }.map { it.key.id })
        assertEquals(listOf(basicGroupChatID(6).toString()), w.source.chats().filter { it.archived }.map { it.key.id })
    }

    @Test
    fun aChannelIsHiddenEvenWhenOnlyTheSupergroupSaysSo() {
        val channel = supergroupChatID(8)
        val w = start(
            listOf(chat(channel, supergroupType(8, channel = false), "News", last = said(channel)), aliceChat()),
            people + supergroup(8, channel = true),
        )
        w.listed(1)
        settle(w.td, w.source)
        assertEquals(listOf("1"), w.source.chats().map { it.key.id })
    }

    @Test
    fun archivingAChatRemovesItAndSaysSo() {
        val w = start(listOf(aliceChat(), chat(basicGroupChatID(5), basicGroupType(5), "Family")), people + basicGroup(5))
        w.listed(2)
        events.clear()
        w.td.update(obj("updateChatPosition", "chat_id" to 1, "position" to position(order = 0)))
        w.listed(1)
        eventually { assertEquals(1, chatEvents("1").size) }
        w.td.update(obj("updateChatPosition", "chat_id" to 1, "position" to position()))
        w.listed(2)
    }

    @Test
    fun forumIsListedAsAGroup() {
        val forum = supergroupChatID(9)
        val w = start(
            listOf(chat(forum, supergroupType(9), "Topics", last = said(forum))),
            people + supergroup(9, forum = true),
        )
        w.listed(1)
        assertTrue(w.chat(forum).isGroup)
        assertFalse(w.chat(forum).request)
        assertTrue(w.source.isForum(forum.toString()))
        assertFalse(w.source.isForum("1"))
    }

    @Test
    fun unreadFromCountAndMark() {
        val w = start(
            listOf(
                aliceChat(unread = 3),
                chat(basicGroupChatID(5), basicGroupType(5), "Family"),
                chat(basicGroupChatID(6), basicGroupType(6), "Flagged", markedUnread = true),
            ),
            people + basicGroup(5) + basicGroup(6),
        )
        w.listed(3)
        assertTrue(w.chat(1).unread)
        assertFalse(w.chat(basicGroupChatID(5)).unread)
        assertTrue(w.chat(basicGroupChatID(6)).unread)

        events.clear()
        w.td.update(obj("updateChatReadInbox", "chat_id" to 1, "last_read_inbox_message_id" to 10, "unread_count" to 0))
        w.td.update(obj("updateChatIsMarkedAsUnread", "chat_id" to basicGroupChatID(6), "is_marked_as_unread" to false))
        w.td.update(obj("updateChatIsMarkedAsUnread", "chat_id" to basicGroupChatID(5), "is_marked_as_unread" to true))
        eventually {
            assertFalse(w.chats().getValue("1").unread)
            assertFalse(w.chats().getValue(basicGroupChatID(6).toString()).unread)
            assertTrue(w.chats().getValue(basicGroupChatID(5).toString()).unread)
        }
        assertEquals(1, chatEvents("1").size)
        assertEquals(listOf("telegram"), chatEvents("1").map { it.key.network })
        assertFalse(chatEvents("1")[0].notify)
    }

    @Test
    fun muteFromChatThenScopeDefault() {
        val w = start(
            listOf(
                chat(1, privateType(1), "Muted person", settings = notificationSettings(muteFor = 3600, useDefault = false)),
                chat(2, privateType(2), "Default person", last = said(2, outgoing = true)),
                chat(basicGroupChatID(5), basicGroupType(5), "Default group"),
                chat(basicGroupChatID(6), basicGroupType(6), "Own setting", settings = notificationSettings(muteFor = 0, useDefault = false)),
            ),
            people + basicGroup(5) + basicGroup(6),
        ) {
            scopeMute["notificationSettingsScopeGroupChats"] = 99_999
        }
        w.listed(4)
        eventually {
            assertTrue(w.chats().getValue("1").muted)
            assertFalse(w.chats().getValue("2").muted)
            assertTrue(w.chats().getValue(basicGroupChatID(5).toString()).muted)
            assertFalse(w.chats().getValue(basicGroupChatID(6).toString()).muted)
        }
        assertEquals(1, w.td.requests("getScopeNotificationSettings").count { it.getJSONObject("scope").getString("@type") == "notificationSettingsScopePrivateChats" })

        events.clear()
        w.td.update(obj("updateScopeNotificationSettings", "scope" to obj("notificationSettingsScopePrivateChats"), "notification_settings" to scopeSettings(7200)))
        eventually { assertTrue(w.chats().getValue("2").muted) }
        assertEquals(1, chatEvents("2").size)
        assertFalse(w.chats().getValue(basicGroupChatID(6).toString()).muted)

        w.td.update(obj("updateChatNotificationSettings", "chat_id" to 1, "notification_settings" to notificationSettings(muteFor = 0, useDefault = false)))
        eventually { assertFalse(w.chats().getValue("1").muted) }
    }

    @Test
    fun mutedChatWithMentionIsNotMuted() {
        val group = basicGroupChatID(5)
        val quiet = basicGroupChatID(6)
        val w = start(
            listOf(
                chat(group, basicGroupType(5), "Mentioned", unread = 4, mentions = 2, settings = notificationSettings(muteFor = 3600, useDefault = false)),
                chat(quiet, basicGroupType(6), "No mentions", unread = 4, settings = notificationSettings(muteFor = 3600, useDefault = false)),
            ),
            people + basicGroup(5) + basicGroup(6),
        )
        w.listed(2)
        assertFalse(w.chat(group).muted)
        assertTrue(w.chat(quiet).muted)

        w.td.update(obj("updateChatUnreadMentionCount", "chat_id" to group, "unread_mention_count" to 0))
        eventually { assertTrue(w.chats().getValue(group.toString()).muted) }
        w.td.update(obj("updateChatUnreadMentionCount", "chat_id" to quiet, "unread_mention_count" to 1))
        eventually { assertFalse(w.chats().getValue(quiet.toString()).muted) }
    }

    @Test
    fun mentionsTheOwnerSilencedStayMuted() {
        val group = basicGroupChatID(5)
        val w = start(
            listOf(
                chat(
                    group, basicGroupType(5), "No mentions please", unread = 4, mentions = 2,
                    settings = notificationSettings(muteFor = 3600, useDefault = false, disableMentions = true, useDefaultMentions = false),
                ),
            ),
            people + basicGroup(5),
        )
        w.listed(1)
        assertTrue(w.chat(group).muted)
    }

    @Test
    fun strangerIsARequest() {
        val w = start(listOf(bobChat()))
        w.listed(1)
        assertTrue(w.chat(2).request)
        eventually { assertEquals(1, w.td.requests("getChatHistory").size) }
        val probe = w.td.requests("getChatHistory")[0]
        assertEquals(2L, probe.getLong("chat_id"))
        assertTrue(probe.getBoolean("only_local"))
        assertEquals(100, probe.getInt("limit"))
        settle(w.td, w.source)
        assertTrue(w.chat(2).request)
    }

    @Test
    fun contactIsNotARequest() {
        val w = start(listOf(aliceChat()))
        w.listed(1)
        assertFalse(w.chat(1).request)
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("getChatHistory").size)
    }

    @Test
    fun aBecomingContactStopsBeingARequest() {
        val w = start(listOf(bobChat()))
        w.listed(1)
        assertTrue(w.chat(2).request)
        w.td.update(entityUpdate(user(2, "Bob", "B", contact = true)))
        eventually { assertFalse(w.chats().getValue("2").request) }
    }

    @Test
    fun theOwnChatIsNeverARequest() {
        val w = start(listOf(chat(me, privateType(me), "Me", last = said(me, outgoing = false))))
        w.listed(1)
        assertFalse(w.chat(me).request)
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("getChatHistory").size)
    }

    @Test
    fun telegramsOwnServiceChatIsNoRequest() {
        val service = 777000L
        val w = start(
            listOf(chat(service, privateType(service), "Telegram", last = said(service, "Login code: 12345"))),
            people + user(service, "Telegram"),
        )
        assertFalse(w.chat(service).request)
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("getChatHistory").size)
    }

    @Test
    fun chatTheOwnerWroteInIsNotARequestWhenTheLastMessageIsTheirs() {
        val w = start(listOf(bobChat(last = said(2, "me again", outgoing = true))))
        w.listed(1)
        assertFalse(w.chat(2).request)
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("getChatHistory").size)
        // Still known after they answer.
        w.td.update(obj("updateChatLastMessage", "chat_id" to 2, "last_message" to said(2, "their reply"), "positions" to listOf(position())))
        eventually { assertEquals("their reply", w.chats().getValue("2").preview) }
        assertFalse(w.chat(2).request)
    }

    @Test
    fun chatTheOwnerWroteInIsNotARequestWhenLocalHistoryHasAnOutgoingMessage() {
        val w = start(listOf(bobChat())) {
            history[2] = listOf(said(2, "hello"), said(2, "my old reply", outgoing = true))
        }
        w.listed(1)
        eventually { assertFalse(w.chats().getValue("2").request) }
        // The answer is remembered: new messages do not ask again.
        w.td.update(obj("updateChatLastMessage", "chat_id" to 2, "last_message" to said(2, "again"), "positions" to listOf(position())))
        eventually { assertEquals("again", w.chats().getValue("2").preview) }
        settle(w.td, w.source)
        assertEquals(1, w.td.requests("getChatHistory").size)
    }

    /** After a login the phone holds only each chat's newest message, so what the owner wrote is known to Telegram alone. */
    @Test
    fun chatTheOwnerWroteInIsNotARequestWhenOnlyTelegramHasTheOutgoingMessage() {
        val w = start(listOf(bobChat())) {
            history[2] = listOf(said(2, "hello"))
            remote[2] = listOf(message(2, 3, "my old reply", from = me, outgoing = true))
        }
        w.listed(1)
        eventually { assertFalse(w.chats().getValue("2").request) }
        val asked = w.td.requests("searchChatMessages")
        assertEquals(1, asked.size)
        assertEquals(2L, asked[0].getLong("chat_id"))
        assertEquals(me, asked[0].getJSONObject("sender_id").getLong("user_id"))
        // The stranger is not told: nothing is opened or read.
        assertEquals(0, w.td.requests("openChat").size)
        assertEquals(0, w.td.requests("viewMessages").size)
    }

    @Test
    fun whomTheOwnerWroteToIsRememberedAcrossARestart() {
        val first = start(listOf(bobChat())) { remote[2] = listOf(message(2, 3, "my old reply", from = me, outgoing = true)) }
        first.listed(1)
        eventually { assertFalse(first.chats().getValue("2").request) }
        settle(first.td, first.source)
        first.source.close()
        first.session.close()

        val second = start(listOf(bobChat()))
        second.listed(1)
        assertFalse(second.chat(2).request)
        settle(second.td, second.source)
        assertEquals(0, second.td.requests("searchChatMessages").size)
    }

    @Test
    fun chatTheOwnerWroteInIsNotARequestWhenAnOutgoingMessageArrivesLive() {
        val w = start(listOf(bobChat()))
        w.listed(1)
        assertTrue(w.chat(2).request)
        w.td.update(obj("updateNewMessage", "message" to said(2, "sent from my phone", outgoing = true)))
        eventually { assertFalse(w.chats().getValue("2").request) }
    }

    @Test
    fun acceptedRequestSurvivesRestart() {
        val first = start(listOf(bobChat()))
        first.listed(1)
        assertTrue(first.chat(2).request)
        events.clear()
        first.source.acceptRequest("2")
        assertFalse(first.chats().getValue("2").request)
        assertEquals(1, chatEvents("2").size)
        assertEquals(listOf("2"), File(dir, "accepted").readLines())
        first.source.close()
        first.session.close()

        val second = start(listOf(bobChat()))
        second.listed(1)
        assertFalse(second.chat(2).request)
        // A second acceptance does not repeat the line.
        second.source.acceptRequest("2")
        assertEquals(listOf("2"), File(dir, "accepted").readLines())
    }

    /** A source that can log out and in again, as the app's can: each login is over a TDLib of its own. */
    private inner class Relogin {
        lateinit var td: FakeTd
        private val make = {
            td = FakeTd {
                scriptReady(me)
                scriptChats(listOf(bobChat()), people, 100)
                on("logOut") {
                    update(authState("authorizationStateLoggingOut"))
                    update(authState("authorizationStateClosed"))
                    ok()
                }
            }.also { fakes += it }
            TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        }
        val source = TelegramSource(make(), context, newSession = make).also { sources += it }

        fun request() = eventually { source.chats().single { it.key.id == "2" } }.request

        /** One account accepts the stranger, then logs out. */
        fun acceptAndLogOut() {
            td.update(authState("authorizationStateReady"))
            assertTrue(request())
            source.acceptRequest("2")
            File(dir, "wrote").writeText("2\n")
            val first = source.session
            first.logOut()
            eventually { assertTrue(first.isClosed) }
            source.idle()
        }
    }

    @Test
    fun whomOneAccountAcceptedIsARequestForTheNext() {
        val app = Relogin()
        app.acceptAndLogOut()
        app.source.restart()
        app.td.update(authState("authorizationStateReady"))
        assertTrue(app.request())
    }

    @Test
    fun aStartOfTheAppBetweenTwoAccountsForgetsTheAcceptedToo() {
        val app = Relogin()
        app.acceptAndLogOut()
        app.source.close()
        assertFalse(File(dir, "accepted").exists())
        assertFalse(File(dir, "wrote").exists())
        val next = start(listOf(bobChat()))
        next.listed(1)
        assertTrue(next.chat(2).request)
    }

    @Test
    fun deletingARequestDeletesLocallyOnly() {
        val w = start(listOf(bobChat(), aliceChat()))
        w.listed(2)
        assertTrue(w.chat(2).request)
        w.source.deleteRequest("2")
        val sent = w.td.requests("deleteChatHistory")
        assertEquals(1, sent.size)
        assertEquals(2L, sent[0].getLong("chat_id"))
        assertTrue(sent[0].getBoolean("remove_from_chat_list"))
        assertFalse(sent[0].getBoolean("revoke"))
        eventually { assertEquals(listOf("1"), w.source.chats().map { it.key.id }) }
    }

    @Test
    fun deletingAChatThatIsNotARequestIsRefused() {
        val w = start(listOf(aliceChat()))
        w.listed(1)
        val failure = runCatching { w.source.deleteRequest("1") }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, w.td.requests("deleteChatHistory").size)
        assertEquals(1, w.source.chats().size)
    }

    @Test
    fun readingARequestSendsNoReceipt() {
        val w = start(listOf(bobChat()))
        w.listed(1)
        assertTrue(w.chat(2).request)
        w.source.markRead("2")
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("viewMessages").size)
        assertEquals(0, w.td.requests("openChat").size)
        assertTrue(w.chat(2).request)
    }

    @Test
    fun idsAreChatAndMessage() {
        assertEquals("-100123:456", tgMessageID(-100123, 456))
        assertEquals(-100123L to 456L, parseTgMessageID("-100123:456"))
        assertEquals(7L to 8L, parseTgMessageID(tgMessageID(7, 8)))
        for (bad in listOf("", "abc", "1", "1:", ":2", "1:x", "x:2", "1:2:3", "+1:2", "1: 2", "01:2", "1:-")) {
            assertNull("'$bad'", parseTgMessageID(bad))
        }
    }

    @Test
    fun previewsNameTheKindAndNeverTheContent() {
        fun preview(type: String) = previewOf(obj(type))
        assertEquals("hello", previewOf(FakeTd.textContent("hello")))
        assertEquals("Photo", preview("messagePhoto"))
        assertEquals("Video", preview("messageVideo"))
        assertEquals("Voice message", preview("messageVoiceNote"))
        assertEquals("Audio", preview("messageAudio"))
        assertEquals("File", preview("messageDocument"))
        assertEquals("Sticker", preview("messageSticker"))
        assertEquals("GIF", preview("messageAnimation"))
        assertEquals("Video message", preview("messageVideoNote"))
        assertEquals("Expired voice message", preview("messageExpiredVoiceNote"))
        assertEquals("Message", preview("messagePoll"))
        assertEquals("Message", preview("messageContact"))
        assertEquals("Message", previewOf(null))
    }

    @Test
    fun sameChatIdOnMessengerStaysApart() {
        val messenger = FakeEngineApi().apply {
            addChat("1", "Messenger One")
            add("1", "m1", "hello", 1000)
        }
        val w = start(listOf(aliceChat()))
        w.listed(1)
        val (rows, failures) = Inbox(listOf(EngineSource.messenger(messenger), w.source)).chats()
        assertEquals(emptyList<String>(), failures)
        assertEquals(setOf(ChatKey("messenger", "1"), ChatKey("telegram", "1")), rows.map { it.key }.toSet())
        assertEquals(2, rows.size)
    }

    @Test
    fun chatsAreLinkedToPeopleOnce() {
        val w = start(
            listOf(aliceChat(), chat(basicGroupChatID(5), basicGroupType(5), "Family"), chat(me, privateType(me), "Me", last = said(me, outgoing = true))),
            people + basicGroup(5),
        )
        w.listed(3)
        eventually { assertEquals(setOf("1" to false, basicGroupChatID(5).toString() to true), links.toSet()) }
        // Another message, a rename, the same chat told twice: still once.
        w.td.update(obj("updateChatTitle", "chat_id" to 1, "title" to "Alice Renamed"))
        w.td.update(obj("updateNewChat", "chat" to aliceChat(unread = 1)))
        w.td.update(obj("updateChatLastMessage", "chat_id" to 1, "last_message" to said(1, "more"), "positions" to listOf(position())))
        eventually { assertEquals("more", w.chats().getValue("1").preview) }
        settle(w.td, w.source)
        assertEquals(2, links.size)
    }

    @Test
    fun endedSessionShowsAsStopped() {
        val w = start(listOf(aliceChat()))
        w.listed(1)
        assertEquals(SourceState(), w.source.state())
        events.clear()
        w.td.update(authState("authorizationStateLoggingOut"))
        w.td.update(authState("authorizationStateClosed"))
        eventually { assertEquals("Telegram ended the session", w.source.state().stopped) }
        assertFalse(w.source.state().reconnectable)
        eventually { assertEquals(1, events.count { parseEvent(it).type == "state" }) }
        assertTrue(events.map(::parseEvent).first { it.type == "state" }.key.network == "telegram")
        // What was known stays readable.
        assertEquals(1, w.source.chats().size)
    }

    @Test
    fun loadsEveryPageOfChats() {
        val groups = (1L..250L).map { chat(basicGroupChatID(it), basicGroupType(it), "Group $it", last = said(-it)) }
        val w = start(groups, people + (1L..250L).map { basicGroup(it) }, pageSize = 100)
        w.listed(250)
        eventually { assertEquals(4, w.td.requests("loadChats").size) }
        for (request in w.td.requests("loadChats")) {
            assertEquals("chatListMain", request.getJSONObject("chat_list").getString("@type"))
            assertEquals(100, request.getInt("limit"))
        }
        settle(w.td, w.source)
        assertEquals(4, w.td.requests("loadChats").size)
        assertEquals(250, events.map(::parseEvent).filter { it.type == "chat" }.map { it.key.id }.toSet().size)
    }

    @Test
    fun answersWhileLoggedOutWithNoChats() {
        val w = start(listOf(aliceChat()), ready = false)
        w.td.beginAuth()
        w.td.update(authState("authorizationStateWaitPhoneNumber"))
        eventually { assertEquals(TgAuth.PHONE, w.session.auth.auth) }
        assertEquals(emptyList<Chat>(), w.source.chats())
        assertEquals(SourceState(), w.source.state())
        settle(w.td, w.source)
        assertEquals(0, w.td.requests("loadChats").size)
        assertEquals(0, w.td.requests("getScopeNotificationSettings").size)
    }
}
