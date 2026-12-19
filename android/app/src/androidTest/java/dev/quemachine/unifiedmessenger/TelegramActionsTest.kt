package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroup
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupChatID
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.chat
import dev.quemachine.unifiedmessenger.FakeTd.Companion.message
import dev.quemachine.unifiedmessenger.FakeTd.Companion.privateType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.reaction
import dev.quemachine.unifiedmessenger.FakeTd.Companion.user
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

/** What TelegramSource does for reactions, quotes, edits and unsending, and what it tells of other people's. */
class TelegramActionsTest {
    private val dir = File(context.cacheDir, "telegram-actions-test")
    private val key = ByteArray(32) { (it * 5 + 3).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val sessions = mutableListOf<TelegramSession>()
    private val sources = mutableListOf<TelegramSource>()
    private val fakes = mutableListOf<FakeTd>()

    private class World(val td: FakeTd, val source: TelegramSource)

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
    private val team = basicGroupChatID(5)

    private fun said(chat: Long, id: Long, text: String = "hi $id", outgoing: Boolean = false, from: Long = chat) =
        message(chat, id, text, from = if (outgoing) me else from, outgoing = outgoing)

    private fun start(chats: List<JSONObject> = listOf(chat(1, privateType(1), "Alice A", 0, said(1, 10)))): World {
        val td = FakeTd {
            scriptReady(me)
            scriptChats(chats, listOf(alice, user(me, "Me"), user(2, "Bob", "B", contact = true), basicGroup(5)))
            scriptSending(me)
            scriptActions(me)
        }.also { fakes += it }
        val session = TelegramSession(dir, key, { td }, 12345, "hash-abc", {}).also { sessions += it }
        val source = TelegramSource(session, context, sendWaitMS = 2000).also { sources += it }
        source.emit = { events += it }
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(chats.size, source.chats().size) }
        return World(td, source)
    }

    private fun World.history(chat: Long, vararg messages: JSONObject) {
        td.history[chat] = messages.sortedByDescending { it.getLong("id") }
    }

    private fun World.page(chat: Long = 1) = source.messages(chat.toString(), 0)

    private fun events(type: String) = events.map(::parseEvent).filter { it.type == type }

    @Test
    fun theFactsOfAMessageComeFromTelegram() {
        val w = start()
        val mine = said(1, 12, "mine", outgoing = true).put("edit_date", 1_700_000_500).put("can_be_edited", true)
            .put("can_be_deleted_for_all_users", true)
            .put("reply_to", obj("messageReplyToMessage", "chat_id" to 1L, "message_id" to 10L))
            .put("interaction_info", obj("messageInteractionInfo", "reactions" to org.json.JSONArray(listOf(reaction("❤️", 2, true, 1, me)))))
        w.history(1, said(1, 10, "see you at six?"), mine)
        val page = w.page()
        val first = page[0]
        assertEquals(Allowed(react = true, reply = true), first.actions)
        assertFalse(first.edited)
        val own = page[1]
        assertTrue(own.edited)
        assertEquals(Quote("1:10", "Alice A", "see you at six?"), own.replyTo)
        assertEquals(listOf(Reaction("❤️", 2, true, listOf("Alice A"))), own.reactions)
        assertEquals(Allowed(react = true, reply = true, edit = true, unsend = true), own.actions)
    }

    @Test
    fun aQuoteReadsTheOriginalNowAndSaysWhenItIsMissingOrUnsent() {
        val w = start()
        val reply = { id: Long, target: Long ->
            said(1, id, "re $target", outgoing = true).put("reply_to", obj("messageReplyToMessage", "chat_id" to 1L, "message_id" to target))
        }
        w.history(1, said(1, 10, "first"), reply(11, 10), reply(12, 5))
        assertEquals(Quote("1:5", missing = true), w.page().last().replyTo)

        w.history(1, said(1, 10, "first, edited"), reply(11, 10))
        assertEquals("first, edited", w.page().last().replyTo!!.body)

        w.source.unsend("1:10")
        eventually { assertEquals(Quote("1:10", unsent = true), w.page().last().replyTo) }
    }

    @Test
    fun aLongOriginalIsClippedInTheQuote() {
        val w = start()
        w.history(
            1,
            said(1, 10, "x".repeat(500)),
            said(1, 11, "re", outgoing = true).put("reply_to", obj("messageReplyToMessage", "chat_id" to 1L, "message_id" to 10L)),
        )
        assertEquals(201, w.page().last().replyTo!!.body.length)
    }

    @Test
    fun reactingReplacesTheOwnersEarlierReactionAndShowsAtOnce() {
        val w = start()
        w.history(1, said(1, 10, "hi"))
        w.source.react("1:10", "👍")
        assertEquals(listOf(Reaction("👍", 1, true)), w.page().single().reactions)
        w.source.react("1:10", "❤️")
        val sent = w.td.requests.filter { it.optString("@type") in setOf("addMessageReaction", "removeMessageReaction") }
        assertEquals(
            listOf("addMessageReaction" to "👍", "removeMessageReaction" to "👍", "addMessageReaction" to "❤️"),
            sent.map { it.getString("@type") to it.getJSONObject("reaction_type").getString("emoji") },
        )
        assertEquals(listOf(Reaction("❤️", 1, true)), w.page().single().reactions)
        eventually { assertTrue(events("reaction").any { it.messageID == "1:10" && !it.notify }) }
    }

    @Test
    fun unreactingTakesItBack() {
        val w = start()
        w.history(1, said(1, 10, "hi"))
        w.source.react("1:10", "👍")
        w.source.unreact("1:10", "👍")
        assertEquals(emptyList<Reaction>(), w.page().single().reactions)
    }

    @Test
    fun aReplyNamesItsTargetAndComesBackQuoted() {
        val w = start()
        w.history(1, said(1, 10, "see you at six?"))
        val id = w.source.reply("1:10", "yes")
        val sent = w.td.requests("sendMessage").single()
        assertEquals(10L, sent.getJSONObject("reply_to").getLong("message_id"))
        assertEquals(1L, sent.getJSONObject("reply_to").getLong("chat_id"))
        assertTrue(id.startsWith("1:5"))
    }

    @Test
    fun editingReplacesTheTextAndMarksItEdited() {
        val w = start()
        w.history(1, said(1, 12, "teh", outgoing = true).put("can_be_edited", true))
        w.source.edit("1:12", "the")
        val shown = w.page().single()
        assertEquals("the", shown.body)
        assertTrue(shown.edited)
        val request = w.td.requests("editMessageText").single()
        assertEquals("the", request.getJSONObject("input_message_content").getJSONObject("text").getString("text"))
    }

    @Test
    fun unsendingRemovesTheMessageForEveryoneWithNoLine() {
        val w = start()
        w.history(1, said(1, 10, "keep"), said(1, 12, "SECRET", outgoing = true).put("can_be_deleted_for_all_users", true))
        w.source.unsend("1:12")
        val request = w.td.requests("deleteMessages").single()
        assertTrue(request.getBoolean("revoke"))
        assertEquals(listOf("keep"), w.page().map { it.body })
        eventually { assertTrue(events("message").any { it.messageID == "1:12" }) }
    }

    @Test
    fun aRefusedActionSaysWhyAndChangesNothing() {
        val w = start()
        w.history(1, said(1, 12, "stays", outgoing = true).put("can_be_edited", true))
        w.td.actionError = "MESSAGE_EDIT_TIME_EXPIRED"
        assertEquals("MESSAGE_EDIT_TIME_EXPIRED", assertThrows(TdError::class.java) { w.source.edit("1:12", "x") }.message)
        assertThrows(TdError::class.java) { w.source.react("1:12", "👍") }
        assertThrows(TdError::class.java) { w.source.unsend("1:12") }
        val shown = w.page().single()
        assertEquals("stays", shown.body)
        assertEquals(emptyList<Reaction>(), shown.reactions)
        assertFalse(shown.edited)
    }

    @Test
    fun anotherNetworksMessageIsRefused() {
        val w = start()
        assertThrows(IllegalArgumentException::class.java) { w.source.react("garbage", "👍") }
        assertThrows(IllegalArgumentException::class.java) { w.source.edit("c1", "x") }
        assertThrows(IllegalStateException::class.java) { w.source.react("999:1", "👍") }
        assertEquals(0, w.td.requests("addMessageReaction").size)
    }

    @Test
    fun aChatThatTakesSomeReactionsOffersOnlyThose() {
        val some = chat(1, privateType(1), "Alice A", 0, said(1, 10))
            .put("available_reactions", obj("chatAvailableReactionsSome", "reactions" to org.json.JSONArray(listOf(obj("reactionTypeEmoji", "emoji" to "👍"), obj("reactionTypeCustomEmoji", "custom_emoji_id" to 7L)))))
        val w = start(listOf(some))
        w.history(1, said(1, 10, "hi"))
        assertEquals(Allowed(react = true, reply = true, emoji = listOf("👍")), w.page().single().actions)
    }

    @Test
    fun aChatThatTakesNoReactionsOffersNone() {
        val none = chat(1, privateType(1), "Alice A", 0, said(1, 10))
            .put("available_reactions", obj("chatAvailableReactionsSome", "reactions" to org.json.JSONArray()))
        val w = start(listOf(none))
        w.history(1, said(1, 10, "hi"))
        assertFalse(w.page().single().actions.react)
        assertTrue(w.page().single().actions.reply)
    }

    @Test
    fun aReactionThisAppCannotDrawIsAPlaceholderWithItsCount() {
        val w = start()
        val custom = obj(
            "messageReaction", "type" to obj("reactionTypeCustomEmoji", "custom_emoji_id" to 99L), "total_count" to 3, "is_chosen" to false,
        )
        w.history(1, said(1, 10, "hi").put("interaction_info", obj("messageInteractionInfo", "reactions" to org.json.JSONArray(listOf(custom)))))
        assertEquals(listOf(Reaction(TG_PLACEHOLDER_REACTION, 3, false)), w.page().single().reactions)
    }

    @Test
    fun aMessageThatHasNotGoneOffersNothing() {
        val w = start()
        w.history(1, said(1, 12, "x", outgoing = true).put("sending_state", obj("messageSendingStateFailed", "can_retry" to true)))
        assertEquals(Allowed(), w.page().single().actions)
    }

    // What other people do.

    private fun World.reactionUpdate(chat: Long, message: Long, vararg reactions: JSONObject) = td.update(
        obj(
            "updateMessageInteractionInfo", "chat_id" to chat, "message_id" to message,
            "interaction_info" to obj("messageInteractionInfo", "reactions" to org.json.JSONArray(reactions.toList())),
        ),
    )

    @Test
    fun aNewReactionToTheOwnersMessageNotifiesWithTheEmojiAndTheName() {
        val w = start()
        w.history(1, said(1, 12, "mine", outgoing = true))
        w.reactionUpdate(1, 12, reaction("❤️", 1, false, 1))
        eventually {
            val news = events("reaction").filter { it.notify }
            assertEquals(1, news.size)
            assertEquals("❤️", news.single().emoji)
            assertEquals("Alice A", news.single().name)
            assertEquals("1:12", news.single().messageID)
        }
    }

    @Test
    fun aReactionToSomeoneElsesMessageIsNotNews() {
        val w = start()
        w.history(1, said(1, 10, "theirs"))
        w.reactionUpdate(1, 10, reaction("❤️", 1, false, 1))
        eventually { assertTrue(events("reaction").isNotEmpty()) }
        settle(w.td, w.source)
        assertTrue(events("reaction").none { it.notify })
    }

    @Test
    fun onlyTheNewReactionIsNewsAndRemovingOneIsNot() {
        val w = start()
        w.history(1, said(1, 12, "mine", outgoing = true))
        w.reactionUpdate(1, 12, reaction("❤️", 1, false, 1))
        eventually { assertEquals(1, events("reaction").count { it.notify }) }
        // Bob joins in: only his is new.
        w.reactionUpdate(1, 12, reaction("❤️", 2, false, 2, 1))
        eventually { assertEquals(2, events("reaction").count { it.notify }) }
        assertEquals("Bob B", events("reaction").filter { it.notify }.last().name)
        // Alice takes hers back, and the same report again says nothing new.
        w.reactionUpdate(1, 12, reaction("❤️", 1, false, 2))
        w.reactionUpdate(1, 12, reaction("❤️", 1, false, 2))
        settle(w.td, w.source)
        assertEquals(2, events("reaction").count { it.notify })
    }

    @Test
    fun aFirstReportOfSeveralReactionsIsTakenAsKnown() {
        val w = start()
        w.history(1, said(1, 12, "mine", outgoing = true))
        w.reactionUpdate(1, 12, reaction("❤️", 2, false, 2, 1))
        eventually { assertTrue(events("reaction").isNotEmpty()) }
        settle(w.td, w.source)
        assertTrue(events("reaction").none { it.notify })
    }

    @Test
    fun theOwnersOwnReactionIsNotNews() {
        val w = start()
        w.history(1, said(1, 12, "mine", outgoing = true))
        w.reactionUpdate(1, 12, reaction("👍", 1, true, me))
        eventually { assertTrue(events("reaction").isNotEmpty()) }
        settle(w.td, w.source)
        assertTrue(events("reaction").none { it.notify })
    }
}
