package dev.polymatheiia.pigeon

import org.json.JSONArray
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

/** Files and voice messages: encrypted in the core's folder, sealed for the screen, no plain copy left. */
class SimplexFilesTest {
    private val dir = File(context.filesDir, "simplex-files-test")
    private val events = CopyOnWriteArrayList<SourceEvent>()
    private val core = FakeSx()
    private val bob = SxFixtures.direct(3, "bob")
    private lateinit var session: SimplexSession
    private lateinit var source: SimplexSource

    @Before
    fun start() {
        dir.deleteRecursively()
        dir.mkdirs()
        File(dir, "conditions").writeText("done")
        core.on("/_get chats") { SxFixtures.chats(bob to null) }
        session = SimplexSession("simplex", dir, { core }, {})
        source = SimplexSource(session, context)
        source.emit = { events += parseEvent(it) }
        session.start()
        session.idle()
    }

    @After
    fun close() {
        source.close()
        dir.deleteRecursively()
    }

    private val files get() = File(dir, "files")

    private fun read(path: String) = Vault.open(context, File(path)).stream().use { it.readBytes().toString(Charsets.UTF_8) }

    private fun fileItem(
        id: Long, status: String, type: String = "file", size: Long = 5, sent: Boolean = false, path: String? = null,
        itemStatus: String = if (sent) "sndSent" else "rcvNew",
    ): JSONObject {
        val item = SxFixtures.item(id, "", sent = sent, status = itemStatus)
        item.getJSONObject("content").getJSONObject("msgContent").put("type", type)
        val file = JSONObject().put("fileId", 1).put("fileName", "doc.bin").put("fileSize", size)
            .put("fileStatus", JSONObject().put("type", status))
        if (path != null) file.put("fileSource", JSONObject().put("filePath", path))
        return item.put("file", file)
    }

    private fun entry(item: JSONObject) = JSONObject().put("chatInfo", bob).put("chatItem", item)

    private fun plainLeft() = File(dir, "tmp").walk().filter { it.isFile }.toList()

    @Test
    fun aSentFileGoesToTheCoreEncryptedAndTheOwnerKeepsASealedCopy() {
        val original = File(context.cacheDir, "voice.m4a").apply { writeText("said") }
        var message = JSONObject()
        core.on("/_send") { command ->
            message = JSONArray(command.removePrefix("/_send @3 json ")).getJSONObject(0)
            val name = message.getJSONObject("fileSource").getString("filePath")
            SxFixtures.newItems(bob, fileItem(5, "sndStored", "voice", sent = true, path = name, itemStatus = "sndNew"))
        }
        val id = source.sendFile("@3", original.path, MediaKind.VOICE, "audio/mp4", "voice.m4a", durationMS = 2600)
        original.delete()
        assertEquals("@3/5", id)
        assertEquals("voice" to 3, message.getJSONObject("msgContent").let { it.getString("type") to it.getInt("duration") })
        assertEquals("key", message.getJSONObject("fileSource").getJSONObject("cryptoArgs").getString("fileKey"))
        assertTrue(File(files, "voice.m4a").exists())
        assertEquals(emptyList<File>(), plainLeft())
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(5, "sndComplete", "voice", sent = true, path = "voice.m4a")) }
        val shown = source.messages("@3", 0).single().media!!
        assertEquals(MediaKind.VOICE, shown.kind)
        assertEquals("said", read(shown.path))
    }

    @Test
    fun aFileThatCannotGoLeavesNothingBehind() {
        val original = File(context.cacheDir, "doc.bin").apply { writeText("x") }
        core.fail("/_send", "CMD")
        assertThrows(SxError::class.java) { source.sendFile("@3", original.path, MediaKind.FILE, "", "doc.bin") }
        assertEquals(emptyList<String>(), files.list().orEmpty().toList())
        assertEquals(emptyList<File>(), plainLeft())
        original.writeText("")
        assertThrows(IllegalArgumentException::class.java) { source.sendFile("@3", original.path, MediaKind.FILE, "", "doc.bin") }
        original.delete()
    }

    @Test
    fun aPictureCarriesASmallPreview() {
        val original = File(context.cacheDir, "photo.png")
        android.graphics.Bitmap.createBitmap(800, 600, android.graphics.Bitmap.Config.ARGB_8888).let { picture ->
            original.outputStream().use { picture.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        var content = JSONObject()
        core.on("/_send") { command ->
            content = JSONArray(command.removePrefix("/_send @3 json ")).getJSONObject(0).getJSONObject("msgContent")
            SxFixtures.newItems(bob, fileItem(6, "sndStored", "image", sent = true, path = "photo.png"))
        }
        source.sendFile("@3", original.path, MediaKind.PHOTO, "image/png", "photo.png")
        assertEquals("image", content.getString("type"))
        assertTrue(content.getString("image").startsWith("data:image/jpg;base64,"))
        assertTrue(content.getString("image").length < 14_000)
        original.delete()
    }

    @Test
    fun aReceivedFileIsFetchedSealedOnce() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvInvitation")) }
        core.on("/freceive") {
            files.mkdirs()
            File(files, "doc.bin").writeText("hello")
            // The core takes it and says later that it is there.
            Thread {
                Thread.sleep(200)
                core.emit(JSONObject().put("type", "rcvFileComplete").put("chatItem", entry(fileItem(7, "rcvComplete", path = "doc.bin"))))
            }.start()
            JSONObject().put("type", "rcvFileAccepted").put("chatItem", entry(fileItem(7, "rcvAccepted", path = "doc.bin")))
        }
        assertEquals("", source.messages("@3", 0).single().media!!.path)
        val path = source.fetch("@3/7")
        assertEquals("hello", read(path))
        assertEquals(path, source.fetch("@3/7"))
        assertEquals(listOf("/freceive 1 encrypt=on"), core.sent("/freceive"))
        assertEquals(emptyList<File>(), plainLeft())
    }

    @Test
    fun aServerTheOwnerDidNotChooseIsAskedAboutFirst() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvInvitation")) }
        core.fail("/freceive 1 encrypt=on", "fileNotApproved")
        core.on("/freceive 1 approved_relays=on") {
            files.mkdirs()
            File(files, "doc.bin").writeText("hello")
            JSONObject().put("type", "rcvFileAccepted").put("chatItem", entry(fileItem(7, "rcvComplete", path = "doc.bin")))
        }
        val refused = assertThrows(NeedsApproval::class.java) { source.fetch("@3/7") }
        assertTrue(refused.message!!.contains("IP address"))
        // Asking again is not the owner's yes: the core is not told that it was approved.
        assertThrows(NeedsApproval::class.java) { source.fetch("@3/7") }
        assertEquals(List(2) { "/freceive 1 encrypt=on" }, core.sent("/freceive"))
        source.approve("@3/7")
        assertEquals("hello", read(source.fetch("@3/7")))
    }

    /** The description of a file can come after it was accepted: the refusal is then an event. */
    @Test
    fun aRefusalThatComesLaterIsAskedAboutToo() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvInvitation")) }
        core.on("/freceive") {
            Thread {
                Thread.sleep(200)
                core.emit(JSONObject().put("type", "chatItemUpdated").put("chatItem", entry(fileItem(7, "rcvAborted"))))
            }.start()
            JSONObject().put("type", "rcvFileAccepted").put("chatItem", entry(fileItem(7, "rcvAccepted")))
        }
        assertThrows(NeedsApproval::class.java) { source.fetch("@3/7") }
    }

    @Test
    fun aSmallVoiceMessageComesByItselfAndALargeFileDoesNot() {
        core.on("/freceive") { JSONObject().put("type", "rcvFileAccepted") }
        core.emit(SxFixtures.newItems(bob, fileItem(8, "rcvInvitation", "voice", size = 4000)))
        session.idle()
        assertEquals(1, core.sent("/freceive").size)
        core.emit(SxFixtures.newItems(bob, fileItem(9, "rcvInvitation", "file", size = 4000)))
        core.emit(SxFixtures.newItems(bob, fileItem(10, "rcvInvitation", "image", size = 600_000)))
        session.idle()
        assertEquals(1, core.sent("/freceive").size)
    }

    private fun complete(type: String = "file") {
        files.mkdirs()
        File(files, "doc.bin").writeText("hello")
        core.emit(JSONObject().put("type", "rcvFileComplete").put("chatItem", entry(fileItem(7, "rcvComplete", type, path = "doc.bin"))))
    }

    private fun later(what: () -> Unit) = Thread {
        Thread.sleep(300)
        what()
    }.apply { start() }

    @Test
    fun aFileTheCoreIsAlreadyReceivingIsWaitedFor() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvAccepted")) }
        core.on("/freceive") {
            later { complete() }
            throw SxError("fileAlreadyReceiving")
        }
        assertEquals("hello", read(source.fetch("@3/7")))
    }

    /** It can be done between the look at the message and the core's answer. */
    @Test
    fun aFileThatArrivedMeanwhileIsNotWaitedFor() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvAccepted")) }
        source.messages("@3", 0)
        core.on("/freceive") {
            complete()
            session.idle()
            throw SxError("fileAlreadyReceiving")
        }
        // As if the event had been handled before anyone waited: only the item says so.
        assertEquals("hello", read(source.fetch("@3/7")))
    }

    /** A screen lets go of what it asked for by itself; the download the core started on its own goes on. */
    @Test
    fun cancellingDoesNotStopTheCoresOwnDownload() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvAccepted", "voice", size = 4000)) }
        core.fail("/freceive", "fileAlreadyReceiving")
        source.messages("@3", 0)
        source.cancel("@3/7")
        var failed: Throwable? = null
        val waiting = Thread { failed = runCatching { source.fetch("@3/7") }.exceptionOrNull() }.apply { start() }
        while (core.sent("/freceive").isEmpty()) Thread.sleep(20)
        Thread.sleep(200)
        source.cancel("@3/7")
        waiting.join(5000)
        assertEquals("Cancelled", failed?.message)
        assertEquals(emptyList<String>(), core.sent("/fcancel"))
    }

    @Test
    fun cancellingADownloadTheOwnerAskedForStopsIt() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(7, "rcvInvitation")) }
        core.on("/freceive") { JSONObject().put("type", "rcvFileAccepted").put("chatItem", entry(fileItem(7, "rcvAccepted"))) }
        val waiting = Thread { runCatching { source.fetch("@3/7") } }.apply { start() }
        while (core.sent("/freceive").isEmpty()) Thread.sleep(20)
        Thread.sleep(200)
        source.cancel("@3/7")
        waiting.join(5000)
        assertEquals(listOf("/fcancel 1"), core.sent("/fcancel"))
    }

    /** The core was still being asked what the message holds. */
    @Test
    fun cancellingBeforeTheCoreIsAskedForTheFileStopsIt() {
        val asked = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        core.on("/_get chat @3") {
            if (Thread.currentThread().name == "fetch") {
                asked.countDown()
                go.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            SxFixtures.page(bob, fileItem(7, "rcvInvitation"))
        }
        core.on("/freceive") { JSONObject().put("type", "rcvFileAccepted").put("chatItem", entry(fileItem(7, "rcvAccepted"))) }
        var failed: Throwable? = null
        val waiting = Thread({ failed = runCatching { source.fetch("@3/7") }.exceptionOrNull() }, "fetch").apply { start() }
        assertTrue(asked.await(5, java.util.concurrent.TimeUnit.SECONDS))
        source.cancel("@3/7")
        go.countDown()
        waiting.join(5000)
        assertEquals("Cancelled", failed?.message)
        assertEquals(emptyList<String>(), core.sent("/freceive"))
    }

    /** Cancelling would delete the upload, which the other side still waits for. */
    @Test
    fun cancellingNeverStopsAnUpload() {
        core.on("/_get chat @3") { SxFixtures.page(bob, fileItem(5, "sndStored", "file", sent = true, path = "gone.bin")) }
        source.cancel("@3/5")
        assertEquals(emptyList<String>(), core.sent("/fcancel"))
    }

    @Test
    fun aRetriedFileGoesUnderItsOwnCopyWithTheQuote() {
        files.mkdirs()
        File(files, "doc.bin").writeText("sealed")
        val failed = fileItem(4, "sndError", sent = true, path = "doc.bin", itemStatus = "sndError")
            .put("quotedItem", JSONObject().put("itemId", 2))
        failed.getJSONObject("file").getJSONObject("fileSource")
            .put("cryptoArgs", JSONObject().put("fileKey", "k").put("fileNonce", "n"))
        core.on("/_get chat @3") { SxFixtures.page(bob, failed) }
        var message = JSONObject()
        core.on("/_send") { command ->
            message = JSONArray(command.removePrefix("/_send @3 json ")).getJSONObject(0)
            val name = message.getJSONObject("fileSource").getString("filePath")
            SxFixtures.newItems(bob, fileItem(5, "sndStored", sent = true, path = name, itemStatus = "sndNew"))
        }
        core.on("/_delete item") {
            // As the core does: the file of the item goes with it.
            File(files, "doc.bin").delete()
            JSONObject().put("type", "chatItemsDeleted").put("chatItemDeletions", JSONArray())
        }
        source.retry("@3/4")
        val source = message.getJSONObject("fileSource")
        assertEquals("sealed", File(files, source.getString("filePath")).readText())
        assertEquals("k", source.getJSONObject("cryptoArgs").getString("fileKey"))
        assertEquals(2L, message.getLong("quotedItemId"))
    }

    @Test
    fun aFailedMessageIsSentAgainAndTheOldOneRemoved() {
        core.on("/_get chat @3") { SxFixtures.page(bob, SxFixtures.item(4, "lost", sent = true, status = "sndError")) }
        core.on("/_send") { SxFixtures.newItems(bob, SxFixtures.item(5, "lost", sent = true, status = "sndNew")) }
        core.on("/_delete item") { JSONObject().put("type", "chatItemsDeleted").put("chatItemDeletions", JSONArray()) }
        assertEquals("@3/5", source.retry("@3/4"))
        assertEquals("/_delete item @3 4 internal", core.sent("/_delete item").single())
        assertFalse(core.sent("/_send").isEmpty())
    }
}
