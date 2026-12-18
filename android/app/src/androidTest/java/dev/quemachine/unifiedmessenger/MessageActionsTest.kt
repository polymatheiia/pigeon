package dev.quemachine.unifiedmessenger

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageActionsTest {
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob")
        add("c1", "m1", "see you at six?", 1000)
        add("c1", "m2", "mine", 2000, fromMe = true, status = "sent")
    }
    private val source = EngineSource.messenger(fake)

    @Test
    fun theFactsOfAMessageAreRead() {
        val json = """[{"id":"m2","chatID":"c1","senderID":"me","senderName":"","body":"yes","status":"sent",
            "timestampMS":5,"fromMe":true,"edited":true,
            "reactions":[{"emoji":"❤️","count":2,"mine":true,"names":["Anna"]}],
            "replyTo":{"messageID":"m1","senderName":"Anna","body":"see you at six?"},
            "actions":{"react":true,"reply":true,"edit":true,"unsend":false,"emoji":["❤️","👍"]}},
            {"id":"m3","chatID":"c1","senderID":"x","senderName":"X","body":"","status":"","timestampMS":6,"fromMe":false,
            "unsent":true,"replyTo":{"messageID":"m2","unsent":true}}]"""
        val (first, second) = parseMessages(json)
        assertEquals(listOf(Reaction("❤️", 2, true, listOf("Anna"))), first.reactions)
        assertEquals(Quote("m1", "Anna", "see you at six?"), first.replyTo)
        assertTrue(first.edited)
        assertEquals(Allowed(react = true, reply = true, edit = true, emoji = listOf("❤️", "👍")), first.actions)
        assertTrue(second.unsent)
        assertEquals(Quote("m2", unsent = true), second.replyTo)
        assertEquals(Allowed(), second.actions)
    }

    @Test
    fun aMessageWithoutFactsHasNone() {
        val message = parseMessages(
            """[{"id":"m1","chatID":"c","senderID":"x","senderName":"X","body":"hi","status":"","timestampMS":1,"fromMe":false}]""",
        ).single()
        assertEquals(emptyList<Reaction>(), message.reactions)
        assertNull(message.replyTo)
        assertFalse(message.edited)
        assertFalse(message.unsent)
    }

    @Test
    fun aReactionEventNamesTheEmojiAndWhoReacted() {
        val event = parseEvent(
            JSONObject().put("type", "reaction").put("chatID", "c1").put("messageID", "m2").put("notify", true)
                .put("emoji", "❤️").put("name", "Anna").toString(),
        )
        assertEquals("reaction", event.type)
        assertEquals("❤️", event.emoji)
        assertEquals("Anna", event.name)
        assertTrue(event.notify)
    }

    @Test
    fun actionsGoToTheEngineAndShowInTheMessages() {
        source.react("m1", "👍")
        assertEquals(listOf("m1" to "👍"), fake.reacted)
        assertEquals(listOf(Reaction("👍", 1, true)), source.messages("c1", 0).first { it.id == "m1" }.reactions)

        source.unreact("m1", "👍")
        assertEquals(emptyList<Reaction>(), source.messages("c1", 0).first { it.id == "m1" }.reactions)

        val id = source.reply("m1", "yes")
        val reply = source.messages("c1", 0).first { it.id == id }
        assertEquals(Quote("m1", "Bob", "see you at six?"), reply.replyTo)

        source.edit("m2", "mine, fixed")
        val edited = source.messages("c1", 0).first { it.id == "m2" }
        assertEquals("mine, fixed", edited.body)
        assertTrue(edited.edited)

        source.unsend("m2")
        val gone = source.messages("c1", 0).first { it.id == "m2" }
        assertTrue(gone.unsent)
        assertEquals("", gone.body)
    }

    @Test
    fun aFailedActionSaysWhyAndChangesNothing() {
        fake.actionFailure = "the network said no"
        val error = assertThrows(IllegalStateException::class.java) { source.react("m1", "👍") }
        assertEquals("the network said no", error.message)
        assertEquals(emptyList<Reaction>(), source.messages("c1", 0).first { it.id == "m1" }.reactions)
        assertThrows(IllegalStateException::class.java) { source.edit("m2", "x") }
        assertEquals("mine", source.messages("c1", 0).first { it.id == "m2" }.body)
    }
}
