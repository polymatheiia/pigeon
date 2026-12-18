package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of the message menu and of replying in a merged thread. */
class MessageActionsPureTest {
    private fun message(actions: Allowed, body: String = "hi", unsent: Boolean = false, reactions: List<Reaction> = emptyList()) =
        Message("m", "Bob", body, "", 1, false, actions = actions, unsent = unsent, reactions = reactions)

    @Test
    fun menuOffersOnlyWhatIsAllowed() {
        val all = Allowed(react = true, reply = true, edit = true, unsend = true)
        assertEquals(
            listOf(MessageActions.Item.REPLY, MessageActions.Item.COPY, MessageActions.Item.EDIT, MessageActions.Item.UNSEND),
            MessageActions.items(message(all)),
        )
        assertEquals(listOf(MessageActions.Item.COPY), MessageActions.items(message(Allowed())))
        assertEquals(listOf(MessageActions.Item.REPLY), MessageActions.items(message(Allowed(reply = true), body = "")))
        assertEquals(emptyList<MessageActions.Item>(), MessageActions.items(message(all, unsent = true)))
    }

    @Test
    fun reactionsAreOnlyThoseTheChatTakes() {
        assertEquals(MessageActions.QUICK, MessageActions.quick(Allowed(react = true)))
        assertEquals(listOf("👍"), MessageActions.quick(Allowed(react = true, emoji = listOf("👍", "🔥"))))
        assertEquals(listOf("🔥"), MessageActions.more(Allowed(react = true, emoji = listOf("👍", "🔥"))))
        assertEquals(listOf("🦄"), MessageActions.quick(Allowed(react = true, emoji = listOf("🦄"))))
        assertEquals(emptyList<String>(), MessageActions.quick(Allowed(react = false)))
        assertEquals(emptyList<String>(), MessageActions.more(Allowed(react = false)))
        assertTrue(MessageActions.more(Allowed(react = true)).none { it in MessageActions.QUICK })
    }

    @Test
    fun tappingYourOwnReactionTakesItBack() {
        val m = message(Allowed(react = true), reactions = listOf(Reaction("👍", 2, true), Reaction("❤️", 1, false)))
        assertTrue(MessageActions.toggle(m, "👍"))
        assertEquals(false, MessageActions.toggle(m, "❤️"))
        assertEquals(false, MessageActions.toggle(m, "🔥"))
    }

    @Test
    fun replyMovesTheChipAndSwitchingItDropsTheReply() {
        val target = ChatKey("whatsapp", "c1")
        assertEquals("whatsapp", MessageActions.chipAfterReply("messenger", target))
        assertEquals(target, MessageActions.replyAfterChip(target, "whatsapp"))
        assertNull(MessageActions.replyAfterChip(target, "messenger"))
        assertNull(MessageActions.replyAfterChip(null, "messenger"))
    }

    @Test
    fun replyingToAQuoteInAMergedThreadFollowsTheChipRule() {
        val wa = ChatKey("whatsapp", "c1")
        val wa2 = ChatKey("whatsapp", "c2")
        val ms = ChatKey("messenger", "m1")
        // The chip goes to the very chat of the quoted message, else to a chat of its network, else nowhere.
        assertEquals(wa2, MessageActions.chipForReply(listOf(ms, wa, wa2), wa2))
        assertEquals(wa, MessageActions.chipForReply(listOf(ms, wa), ChatKey("whatsapp", "other")))
        assertNull(MessageActions.chipForReply(listOf(ms), wa))
        // The chip then names the reply's network, and the reply survives only on that network.
        val chip = MessageActions.chipForReply(listOf(ms, wa), wa)!!
        assertEquals(chip.network, MessageActions.chipAfterReply(ms.network, wa))
        assertEquals(wa, MessageActions.replyAfterChip(wa, chip.network))
        assertNull(MessageActions.replyAfterChip(wa, ms.network))
    }

    @Test
    fun quoteAndReactionWords() {
        assertEquals("Bob\nsee you", MessageActions.quoteText(Quote("1", "Bob", "see you")))
        assertEquals("Message unsent", MessageActions.quoteText(Quote("1", unsent = true)))
        assertEquals("Original message not loaded", MessageActions.quoteText(Quote("1", missing = true)))
        assertEquals("❤️ 2  👍", MessageActions.summary(listOf(Reaction("❤️", 2, true), Reaction("👍", 1, false))))
    }
}
