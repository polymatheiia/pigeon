package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** SimpleX as the screens use it, over a core that answers from the fixtures. */
class SimplexSourceTest {
    private val dir = File(context.cacheDir, "simplex-source-test")
    private val events = CopyOnWriteArrayList<SourceEvent>()
    private val links = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private val core = FakeSx()
    private lateinit var session: SimplexSession
    private lateinit var source: SimplexSource

    private val bob = SxFixtures.direct(3, "bob")
    private val club = SxFixtures.group(1, "Club")
    private val stranger = SxFixtures.direct(5, "stranger").apply {
        getJSONObject("contact").put("contactRequestId", 4).remove("activeConn")
    }
    private val card = SxFixtures.direct(2, "Ask SimpleX Team").apply { getJSONObject("contact").remove("activeConn") }

    @Before
    fun start() {
        dir.deleteRecursively()
        dir.mkdirs()
        File(dir, "conditions").writeText("done")
        core.on("/_get chats") {
            SxFixtures.chats(
                bob to SxFixtures.item(8, "hello", at = "2026-12-24T10:00:00Z"),
                club to SxFixtures.item(9, "all", member = "Carol", at = "2026-12-24T11:00:00Z"),
                stranger to null, card to null,
            )
        }
        session = SimplexSession("simplex", dir, { core }, { events += parseEvent(it) })
        source = SimplexSource(session, context) { id, group -> links += id to group }
        source.emit = { events += parseEvent(it) }
        session.start()
        session.idle()
    }

    @After
    fun close() {
        source.close()
        dir.deleteRecursively()
    }

    private fun emit(event: JSONObject) {
        core.emit(event)
        session.idle()
    }

    private fun chat(id: String) = source.chats().first { it.key.id == id }

    @Test
    fun theListIsTheCoresChatsWithoutItsOwnCards() {
        assertEquals(setOf("@3", "#1", "@5"), source.chats().map { it.key.id }.toSet())
        assertEquals("hello" to false, chat("@3").let { it.preview to it.request })
        assertEquals(true, chat("@5").request)
        assertEquals(true, chat("#1").isGroup && chat("#1").encrypted)
        // A request is nobody to the registry until it is accepted.
        assertEquals(setOf("@3" to false, "#1" to true), links.toSet())
    }

    @Test
    fun aNewMessageShowsTheChatUnreadAndNotifies() {
        events.clear()
        emit(SxFixtures.newItems(bob, SxFixtures.item(10, "news", at = "2026-12-24T12:00:00Z")))
        assertEquals("news" to true, chat("@3").let { it.preview to it.unread })
        val event = events.single { it.type == "message" }
        assertEquals(Triple("@3", "@3/10", true), Triple(event.key.id, event.messageID, event.notify))
        source.markRead("@3")
        assertEquals(false, chat("@3").unread)
        assertEquals(listOf("/_read chat @3"), core.sent("/_read"))
    }

    @Test
    fun aMessageIsSentPendingAndTheReceiptChangesIt() {
        core.on("/_send") { SxFixtures.newItems(bob, SxFixtures.item(11, "out", sent = true, status = "sndNew")) }
        assertEquals("@3/11", source.send("@3", "out \"quoted\""))
        val sent = core.sent("/_send").single()
        val body = JSONArray(sent.removePrefix("/_send @3 json ")).getJSONObject(0)
        assertEquals("out \"quoted\"", body.getJSONObject("msgContent").getString("text"))
        events.clear()
        emit(
            JSONObject().put("type", "chatItemsStatusesUpdated")
                .put("chatItems", SxFixtures.newItems(bob, SxFixtures.item(11, "out", sent = true, status = "sndRcvd")).getJSONArray("chatItems")),
        )
        assertEquals("send_status" to "delivered", events.single().let { it.type to it.status })
    }

    @Test
    fun replyEditDeleteAndReactSayWhatTheyMean() {
        core.on("/_get chat @3") { SxFixtures.page(bob, SxFixtures.item(8, "mine", sent = true)) }
        core.on("/_send") { SxFixtures.newItems(bob, SxFixtures.item(12, "re", sent = true)) }
        core.on("/_update item") { JSONObject().put("type", "chatItemUpdated") }
        core.on("/_delete item") { JSONObject().put("type", "chatItemsDeleted").put("chatItemDeletions", JSONArray()) }
        core.on("/_reaction") { JSONObject().put("type", "cmdOk") }
        source.reply("@3/8", "re")
        assertEquals(8, JSONArray(core.sent("/_send").single().removePrefix("/_send @3 json ")).getJSONObject(0).getInt("quotedItemId"))
        source.edit("@3/8", "better")
        assertTrue(core.sent("/_update item @3 8 json ").single().contains("better"))
        source.unsend("@3/8")
        assertEquals("/_delete item @3 8 broadcast", core.sent("/_delete item").single())
        source.react("@3/8", "\u2764")
        source.unreact("@3/8", "\u2764\uFE0F")
        assertEquals(listOf("on", "off"), core.sent("/_reaction @3 8 ").map { it.split(" ")[3] })
        assertThrows(IllegalArgumentException::class.java) { source.react("@3/8", "\uD83E\uDD84") }
    }

    @Test
    fun aDeletionLeavesTheChatShowingWhatIsNewestNow() {
        core.on("/_get chat @3 count=1") { SxFixtures.page(bob, SxFixtures.item(7, "earlier")) }
        events.clear()
        emit(
            JSONObject().put("type", "chatItemsDeleted").put("timed", true).put(
                "chatItemDeletions",
                JSONArray().put(JSONObject().put("deletedChatItem", JSONObject().put("chatInfo", bob).put("chatItem", SxFixtures.item(8, "hello")))),
            ),
        )
        assertEquals("earlier", chat("@3").preview)
        assertEquals("@3/8", events.single { it.type == "message" }.messageID)
    }

    @Test
    fun aReactionToTheOwnersMessageIsNews() {
        events.clear()
        val event = SxFixtures.result("chatItemReaction")
        val outer = event.getJSONObject("reaction")
        outer.put("chatInfo", bob)
        val reaction = outer.getJSONObject("chatReaction")
        reaction.put("chatDir", JSONObject().put("type", "directRcv"))
        reaction.put("chatItem", SxFixtures.item(8, "mine", sent = true))
        emit(event)
        val news = events.single { it.type == "reaction" }
        assertEquals(Triple(true, "bob", "\uD83D\uDC4D"), Triple(news.notify, news.name, news.emoji))
    }

    @Test
    fun aRequestIsAnsweredOrForgotten() {
        assertThrows(IllegalStateException::class.java) { source.send("@5", "hi") }
        source.markRead("@5")
        assertEquals(emptyList<String>(), core.sent("/_read"))
        source.acceptRequest("@5")
        assertEquals(listOf("/_accept 4"), core.sent("/_accept "))
        assertEquals(false, chat("@5").request)

        val request = SxFixtures.result("receivedContactRequest")
        request.getJSONObject("contactRequest").put("contactRequestId", 9).put("contactId_", 7)
        request.getJSONObject("chat_").put("chatInfo", SxFixtures.direct(7, "second").apply {
            getJSONObject("contact").put("contactRequestId", 9).remove("activeConn")
        })
        emit(request)
        assertEquals(true, chat("@7").request)
        source.deleteRequest("@7")
        assertEquals(listOf("/_reject 9"), core.sent("/_reject"))
        assertEquals(false, source.chats().any { it.key.id == "@7" })
    }

    /** A request the core made no contact of yet: the answer to accepting it carries the contact. */
    @Test
    fun anAcceptedRequestWithNoContactYetStaysAsItsContact() {
        val request = SxFixtures.result("receivedContactRequest")
        request.getJSONObject("contactRequest").put("contactRequestId", 9).remove("contactId_")
        request.remove("chat_")
        emit(request)
        assertEquals(true, chat("!9").request)
        core.on("/_accept 9") {
            JSONObject().put("type", "acceptingContactRequest").put("contact", SxFixtures.contact(8, "new friend"))
        }
        source.acceptRequest("!9")
        assertEquals(false, source.chats().any { it.key.id == "!9" })
        assertEquals("new friend" to false, chat("@8").let { it.name to it.request })
    }

    @Test
    fun aPageStartsBeforeTheOneGiven() {
        core.on("/_get chat @3") { SxFixtures.page(bob, SxFixtures.item(4, "old"), SxFixtures.item(5, "newer")) }
        assertEquals(listOf("@3/4", "@3/5"), source.messages("@3", 0).map { it.id })
        source.messages("@3", 1000, "@3/4")
        assertEquals(listOf("/_get chat @3 count=50", "/_get chat @3 before=4 count=50"), core.sent("/_get chat @3"))
        assertTrue(source.loadOlder("@3"))
    }

    @Test
    fun contactsAreFoundByNameAndMessagesByText() {
        assertEquals(listOf(Person("@3", "bob")), source.search("BO"))
        assertEquals("@3", source.startChat("@3"))
        core.on("/_get chat ") { SxFixtures.page(bob) }
        core.on("/_get chat @3 count=20 search=needle") { SxFixtures.page(bob, SxFixtures.item(4, "a needle")) }
        assertEquals(listOf("@3/4"), source.searchMessages("needle").map { it.messageID })
    }

    @Test
    fun whatIsClosedTakesNothing() {
        emit(
            JSONObject().put("type", "deletedMemberUser").put("groupInfo", SxFixtures.group(1, "Club", "removed").getJSONObject("groupInfo")),
        )
        assertThrows(IllegalStateException::class.java) { source.send("#1", "hi") }
        emit(SxFixtures.result("contactAnotherClient"))
        assertEquals(SX_ANOTHER_CLIENT, source.state().stopped)
    }
}
