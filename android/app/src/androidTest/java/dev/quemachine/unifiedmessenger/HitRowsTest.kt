package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a search result row says, as plain data. */
class HitRowsTest {
    private val labels = mapOf("messenger" to "Messenger", "whatsapp1" to "WhatsApp 1")
    private val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette

    private fun hit(network: String = "messenger", message: String = "m1", group: Boolean = false, fromMe: Boolean = false) =
        SearchHit(ChatKey(network, "c1"), "Bob", group, message, "text", 1000, fromMe)

    @Test
    fun aChatHitIsToldChatAndAMessageHitMessage() {
        assertEquals(listOf("Chat"), ChatRows.hitBadges(hit(message = "")).map { it.text })
        assertEquals(listOf("Message"), ChatRows.hitBadges(hit()).map { it.text })
    }

    @Test
    fun aGroupAndYourOwnWordsAreSaidToo() {
        assertEquals(listOf("Message", "Group", "From you"), ChatRows.hitBadges(hit(group = true, fromMe = true)).map { it.text })
        assertEquals(listOf("Chat", "Group"), ChatRows.hitBadges(hit(message = "", group = true, fromMe = true)).map { it.text })
    }

    @Test
    fun theBadgesAreInfoNotUnread() {
        assertTrue(ChatRows.hitBadges(hit(group = true, fromMe = true)).all { it.kind == BadgeKind.INFO })
    }

    @Test
    fun theNetworkHasItsLetterAndNameAndAColourOnlyIfAsked() {
        val plain = ChatRows.hitMarks(hit(), labels, palette, coloursOn = false).single()
        assertEquals("M", plain.letter)
        assertEquals("Messenger", plain.label)
        assertNull(plain.colour)
        assertEquals(palette.networkMessenger, ChatRows.hitMarks(hit(), labels, palette, coloursOn = true).single().colour)
        assertEquals("W", ChatRows.hitMarks(hit("whatsapp1"), labels, palette, false).single().letter)
    }
}
