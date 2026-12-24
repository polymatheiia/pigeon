package dev.polymatheiia.pigeon

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The transport over the C calls, and the core's JSON read into the app's types: what the fixtures hold. */
class SxTransportTest {
    private class Calls(private val answer: String = """{"result":{"type":"cmdOk"}}""") : SxCalls {
        val events = LinkedBlockingQueue<String>()
        @Volatile var closedStore = false
        override fun command(command: String) = answer
        override fun receive(): String = events.poll(20, TimeUnit.MILLISECONDS) ?: ""
        override fun encryptFile(from: String, to: String) = """{"type":"result","cryptoArgs":{"fileKey":"k","fileNonce":"n"}}"""
        override fun decryptFile(from: String, key: String, nonce: String, to: String) = ""
        override fun closeStore() { closedStore = true }
    }

    private val words = SxWords("unsupported", "code changed", "off", "invited")

    @Test
    fun anErrorSaysWhatKindAndNeverTheCommand() {
        val transport = CoreTransport(Calls(SxFixtures.raw("/_delete item @3 12")))
        val refused = assertThrows(SxError::class.java) { transport.send("/_send @3 json secret words") }
        assertEquals("chatNotStarted", refused.type)
        assertEquals(false, refused.message!!.contains("secret"))
        assertEquals("CMD", assertThrows(SxError::class.java) { sxAnswer(SxFixtures.raw("/_send @3 json [{\"msgContent\": {\"type\": \"text\", \"text\": \"from-restored")) }.type)
        assertEquals("noAnswer", assertThrows(SxError::class.java) { sxAnswer("not json") }.type)
        transport.close()
    }

    @Test
    fun eventsComeInOrderAndOneThatIsBadStopsNothing() {
        val calls = Calls()
        val transport = CoreTransport(calls)
        val got = LinkedBlockingQueue<String>()
        transport.listen { got += it.getString("type") }
        listOf("""{"result":{"type":"a"}}""", "junk", """{"error":{"type":"error"}}""", """{"result":{"type":"b"}}""").forEach(calls.events::add)
        assertEquals("a", got.poll(5, TimeUnit.SECONDS))
        assertEquals("b", got.poll(5, TimeUnit.SECONDS))
        assertEquals("k", transport.encryptFile("x", "y").getString("fileKey"))
        transport.close()
        assertEquals(true, calls.closedStore)
        assertThrows(SxError::class.java) { transport.send("/u") }
    }

    @Test
    fun theChatListOfTheCoreIsRead() {
        val chats = SxFixtures.result("apiChats").getJSONArray("chats")
        val read = (0 until chats.length()).mapNotNull { sxChat(chats.getJSONObject(it).getJSONObject("chatInfo")) }
        // The notes folder is not a chat, and the core's own contact card is marked as one.
        assertEquals(listOf("testbob" to false, "Ask SimpleX Team" to true), read.take(2).map { it.name to it.card })
        assertEquals("@3", read[0].id)
    }

    @Test
    fun aPageOfTheCoreBecomesMessagesWithoutItsOwnNotes() {
        val items = SxFixtures.result("apiChat").getJSONObject("chat").getJSONArray("chatItems")
        val read = (0 until items.length()).mapNotNull { sxMessage("@3", items.getJSONObject(it), "testbob", words) }
        assertEquals(false, read.any { it.body == "chat banner" || it.body.startsWith("This conversation") || it.body.startsWith("Full deletion") })
        val one = read.first { it.body == "one edited" }
        assertEquals("@3/8", one.id)
        assertEquals(true, one.fromMe && one.edited && one.actions.edit && one.actions.unsend)
        assertEquals("delivered", one.status)
        assertEquals(listOf(Reaction("\uD83D\uDC4D", 1, false)), one.reactions)
        val file = read.first { it.media != null }
        assertEquals("doc.bin" to 51000L, file.media!!.name to file.media!!.size)
    }

    @Test
    fun whatIsNotKnownIsSaidAsSuchAndNotDropped() {
        val item = SxFixtures.item(4, "").apply { getJSONObject("content").getJSONObject("msgContent").put("type", "hologram") }
        assertEquals("unsupported", sxMessage("@3", item, "a", words)!!.body)
        val line = JSONObject(item.toString()).apply { put("content", JSONObject().put("type", "rcvSomethingNew")) }
        line.getJSONObject("meta").put("itemText", "something happened")
        assertEquals("something happened", sxMessage("@3", line, "a", words)!!.body)
    }

    @Test
    fun aChangedSecurityCodeIsALineInTheThread() {
        val item = SxFixtures.item(9, "security code changed").put(
            "content",
            JSONObject().put("type", "rcvConnEvent").put("rcvConnEvent", JSONObject().put("type", "verificationCodeReset")),
        )
        val line = sxMessage("@3", item, "a", words)!!
        assertEquals("key-changed" to "code changed", line.notice to line.body)
    }

    /** A full disk is only said in the words of the core's exception, as seen on the desktop core. */
    @Test
    fun whatAnExceptionSaysIsKeptAndNeverShown() {
        val said = "sx.copy: copyData:hPutBuf: permission denied (Disk quota exceeded)"
        val answer = JSONObject().put("error", JSONObject().put("type", "error").put("errorType", JSONObject().put("type", "exception").put("message", said)))
        val error = assertThrows(SxError::class.java) { sxAnswer(answer.toString()) }
        assertEquals("exception" to said, error.type to error.detail)
        assertEquals("SimpleX refused the request.", error.message)
    }
}
