package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroup
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupChatID
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.chat
import dev.quemachine.unifiedmessenger.FakeTd.Companion.error
import dev.quemachine.unifiedmessenger.FakeTd.Companion.message
import dev.quemachine.unifiedmessenger.FakeTd.Companion.ok
import dev.quemachine.unifiedmessenger.FakeTd.Companion.privateType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.user
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Telegram's search and its server-side scheduled messages, against a scripted TDLib. */
class TelegramOrganiseTest {
    private val dir = File(context.cacheDir, "telegram-organise-test")
    private val key = ByteArray(32) { (it * 5 + 3).toByte() }
    private val sessions = mutableListOf<TelegramSession>()
    private val sources = mutableListOf<TelegramSource>()
    private val fakes = mutableListOf<FakeTd>()
    private val me = 42L
    private val team = basicGroupChatID(5)

    @Before fun clean() {
        dir.deleteRecursively()
    }

    @After fun close() {
        sources.forEach { it.close() }
        sessions.forEach { it.close() }
        fakes.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun said(chat: Long, id: Long, text: String, date: Int = 1_700_000_000) = message(chat, id, text, from = chat, date = date)

    private class World(val td: FakeTd, val source: TelegramSource)

    private fun start(script: FakeTd.() -> Unit = {}): World {
        val chats = listOf(
            chat(1, privateType(1), "Alice A", 0, said(1, 10, "hi")),
            chat(team, basicGroupType(5), "Team Zoo", 0, said(team, 20, "hello team")),
        )
        val td = FakeTd {
            scriptReady(me)
            scriptChats(chats, listOf(user(1, "Alice", "A", contact = true), user(me, "Me"), basicGroup(5)))
            scriptSending(me)
            script()
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context, sendWaitMS = 2000).also { sources += it }
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(chats.size, source.chats().size) }
        return World(td, source)
    }

    private fun ids(vararg ids: Long) = obj("chats", "total_count" to ids.size, "chat_ids" to ids.toList())

    private fun found(vararg messages: JSONObject) =
        obj("foundMessages", "total_count" to messages.size, "messages" to messages.toList(), "next_offset" to "")

    @Test
    fun searchFindsChatsByNameAndMessagesOnTheServers() {
        val w = start {
            on("searchChats") { ids(team) }
            on("searchMessages") { request ->
                if (request.getJSONObject("chat_list").getString("@type") == "chatListMain") found(said(1, 11, "the zoo trip", date = 1_700_000_500)) else found()
            }
        }
        val hits = w.source.searchMessages("zoo")
        assertEquals(listOf("1:11", ""), hits.map { it.messageID })
        assertEquals(ChatKey("telegram", "1"), hits[0].key)
        assertEquals("the zoo trip", hits[0].text)
        assertEquals("Team Zoo", hits[1].chatName)
        assertTrue(hits[1].isChat)
        assertTrue(hits[1].isGroup)
        assertEquals("zoo", w.td.requests("searchMessages").first().getString("query"))
    }

    @Test
    fun searchAsksTheArchiveToo() {
        val w = start {
            on("searchChats") { ids() }
            on("searchMessages") { request ->
                if (request.getJSONObject("chat_list").getString("@type") == "chatListArchive") found(said(1, 12, "archived zoo")) else found()
            }
        }
        assertEquals(listOf("archived zoo"), w.source.searchMessages("zoo").map { it.text })
        assertEquals(
            listOf("chatListMain", "chatListArchive"),
            w.td.requests("searchMessages").map { it.getJSONObject("chat_list").getString("@type") },
        )
    }

    @Test
    fun aBlankQueryAsksNothingAndAMessageOfAnUnknownChatIsLeftOut() {
        val w = start {
            on("searchChats") { ids() }
            on("searchMessages") { found(said(999, 1, "from nowhere")) }
        }
        assertEquals(emptyList<SearchHit>(), w.source.searchMessages("  "))
        assertTrue(w.td.requests("searchChats").isEmpty())
        assertEquals(emptyList<SearchHit>(), w.source.searchMessages("nowhere"))
    }

    @Test
    fun aFailedSearchIsAnError() {
        val w = start { on("searchChats") { error(500, "down") } }
        assertThrows(TdError::class.java) { w.source.searchMessages("x") }
    }


    private val at get() = System.currentTimeMillis() + 3_600_000

    @Test
    fun scheduleAsksTelegramToSendAtTheDateAndSendsNothingNow() {
        val w = start()
        val time = at
        val m = w.source.schedule("1", "see you", time)
        val request = w.td.requests("sendMessage").single()
        val state = request.getJSONObject("options").getJSONObject("scheduling_state")
        assertEquals("messageSchedulingStateSendAtDate", state.getString("@type"))
        assertEquals(time / 1000, state.getLong("send_date"))
        assertEquals("see you", request.getJSONObject("input_message_content").getJSONObject("text").getString("text"))
        assertEquals(ChatKey("telegram", "1"), m.key)
        assertEquals(ScheduleState.SCHEDULED, m.state)
    }

    @Test
    fun aTimeTelegramWouldRefuseIsRefusedBeforeAsking() {
        val w = start()
        assertThrows(IllegalArgumentException::class.java) { w.source.schedule("1", "x", System.currentTimeMillis() + 2000) }
        assertThrows(IllegalArgumentException::class.java) { w.source.schedule("1", "  ", at) }
        assertTrue(w.td.requests("sendMessage").isEmpty())
    }

    @Test
    fun aStoppedNetworkSchedulesNothing() {
        val w = start()
        w.td.update(authState("authorizationStateClosed"))
        eventually { assertTrue(w.source.state().stopped.isNotEmpty()) }
        assertThrows(IllegalStateException::class.java) { w.source.schedule("1", "x", at) }
        assertTrue(w.td.requests("sendMessage").isEmpty())
    }

    @Test
    fun aStoppedNetworkEditsMovesCancelsAndSendsNothingScheduled() {
        val w = start {
            on("editMessageText") { ok() }
            on("editMessageSchedulingState") { ok() }
            on("deleteMessages") { ok() }
        }
        w.td.update(authState("authorizationStateClosed"))
        eventually { assertTrue(w.source.state().stopped.isNotEmpty()) }
        val tries = listOf<() -> Unit>(
            { w.source.editScheduled("1:70", "edited") },
            { w.source.moveScheduled("1:70", at) },
            { w.source.cancelScheduled("1:70") },
            { w.source.sendScheduledNow("1:70") },
        )
        for (attempt in tries) assertThrows(Exception::class.java) { attempt() }
        for (call in listOf("editMessageText", "editMessageSchedulingState", "deleteMessages")) {
            assertTrue("$call was asked of a stopped network", w.td.requests(call).isEmpty())
        }
    }

    private fun scheduledOnServer(vararg ids: Long, chat: Long = 1, time: Long): JSONObject {
        val list = ids.map { id ->
            message(chat, id, "later $id", outgoing = true, from = me).put(
                "scheduling_state", obj("messageSchedulingStateSendAtDate", "send_date" to (time / 1000).toInt()),
            )
        }
        return obj("messages", "total_count" to list.size, "messages" to list)
    }

    @Test
    fun scheduledListsWhatTelegramHoldsForTheChatsThatHaveSome() {
        val time = at
        val w = start {
            on("getChatScheduledMessages") { request ->
                if (request.getLong("chat_id") == 1L) scheduledOnServer(70, 71, time = time) else scheduledOnServer(time = time)
            }
        }
        w.td.update(obj("updateChatHasScheduledMessages", "chat_id" to 1L, "has_scheduled_messages" to true))
        eventually {
            val list = w.source.scheduled()
            assertEquals(listOf("1:70", "1:71"), list.map { it.id })
            assertEquals(listOf("later 70", "later 71"), list.map { it.body })
            assertEquals(time / 1000 * 1000, list[0].sendAtMS)
        }
    }

    @Test
    fun scheduledAsksOnlyTheChatsThatSaySo() {
        val w = start { on("getChatScheduledMessages") { scheduledOnServer(time = System.currentTimeMillis()) } }
        assertEquals(emptyList<ScheduledMessage>(), w.source.scheduled())
        assertTrue(w.td.requests("getChatScheduledMessages").isEmpty())
    }

    @Test
    fun editMoveSendNowAndCancelAreTelegramsOwnCalls() {
        val w = start {
            on("editMessageText") { ok() }
            on("editMessageSchedulingState") { ok() }
            on("deleteMessages") { ok() }
        }
        w.source.editScheduled("1:70", "edited")
        assertEquals("edited", w.td.requests("editMessageText").single().getJSONObject("input_message_content").getJSONObject("text").getString("text"))
        val time = at
        w.source.moveScheduled("1:70", time)
        assertEquals(
            time / 1000,
            w.td.requests("editMessageSchedulingState").single().getJSONObject("scheduling_state").getLong("send_date"),
        )
        w.source.sendScheduledNow("1:70")
        val now = w.td.requests("editMessageSchedulingState")[1]
        assertTrue("no scheduling state means send at once", !now.has("scheduling_state"))
        w.source.cancelScheduled("1:70")
        val deleted = w.td.requests("deleteMessages").single()
        assertEquals(JSONArray(listOf(70L)).toString(), deleted.getJSONArray("message_ids").toString())
        assertTrue(deleted.getBoolean("revoke"))
    }

    @Test
    fun theAppDoesNotRunTelegramsSchedulesItself() {
        val w = start()
        w.source.runDue()
        assertEquals(0L, w.source.nextDueMS())
        assertEquals(emptyList<ScheduledMessage>(), w.source.scheduledNotices())
    }
}
