package dev.polymatheiia.pigeon

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class MatrixSourceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "matrix-test")
    private val fake = FakeMatrix()
    private val events = mutableListOf<SourceEvent>()
    private lateinit var session: MatrixSession
    private lateinit var source: MatrixSource

    @Before fun signIn() {
        dir.deleteRecursively()
        session = MatrixSession(context, dir) { fake }
        val made = session.begin("http://server")
        session.finish(made)
        source = MatrixSource(session, "matrix")
        source.emit = { synchronized(events) { events.add(parseEvent(it)) } }
    }

    @After fun clean() {
        source.close()
        dir.deleteRecursively()
    }

    private fun told(): List<SourceEvent> {
        source.idle()
        return synchronized(events) { events.toList().also { events.clear() } }
    }

    @Test fun roomsAreChatsAndInvitesAreRequests() {
        fake.roomsNow.add(matrixRoom("!a"))
        fake.roomsNow.add(matrixRoom("!b", "Club", invite = true, direct = false))
        fake.listener.roomsChanged()
        assertEquals(listOf("!a", "!b"), told().map { it.key.id })
        val (a, b) = source.chats()
        assertTrue(a.encrypted && !a.request && !a.isGroup)
        assertTrue(b.request && b.isGroup)
    }

    @Test fun messagesArePagedFromTheLoadedTimelineAndOlderOnesAreAskedFor() {
        fake.timelines["!a"] = (51..60).map { matrixItem("\$$it", at = it.toLong()) }.toMutableList()
        fake.history["!a"] = mutableListOf((1..50).map { matrixItem("\$$it", at = it.toLong()) })
        val newest = source.messages("!a", 0)
        assertEquals(50, newest.size)
        assertEquals("!a \$60", newest.last().id)
        val older = source.messages("!a", newest.first().timestampMS, newest.first().id)
        assertEquals(10, older.size)
        assertEquals("!a \$10", older.last().id)
        assertTrue(source.loadOlder("!a"))
        assertTrue(source.nothingOlder("!a"))
    }

    @Test fun deletedAndUndecryptableSayWhatTheyAreAndTakeNoActions() {
        fake.timelines["!a"] = mutableListOf(
            matrixItem("\$1", "", kind = MatrixKind.DELETED, own = true),
            matrixItem("\$2", "", kind = MatrixKind.UNDECRYPTABLE),
        )
        val (deleted, locked) = source.messages("!a", 0)
        assertTrue(deleted.unsent)
        assertEquals(context.getString(R.string.matrix_waiting_for_key), locked.body)
        assertFalse(deleted.actions.react || locked.actions.reply)
    }

    @Test fun replyEditAndThreadGoOutWithTheirRelations() {
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1").copy(threadRoot = "\$root"), matrixItem("\$2", own = true))
        assertEquals("!a \$sent1", source.reply("!a \$1", "yes"))
        source.edit("!a \$2", "fixed")
        val reply = JSONObject(fake.sent[0].second).getJSONObject("m.relates_to")
        assertEquals("m.thread", reply.getString("rel_type"))
        assertEquals("\$root", reply.getString("event_id"))
        assertEquals("\$1", reply.getJSONObject("m.in_reply_to").getString("event_id"))
        val edit = JSONObject(fake.sent[1].second)
        assertEquals("fixed", edit.getJSONObject("m.new_content").getString("body"))
        assertEquals("m.replace", edit.getJSONObject("m.relates_to").getString("rel_type"))
    }

    @Test fun aReactionIsOnlyFlippedWhenThatIsWanted() {
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1").copy(reactions = listOf(MatrixReaction("x", listOf("@me:test"), true))))
        source.react("!a \$1", "x")
        source.unreact("!a \$1", "y")
        source.unreact("!a \$1", "x")
        assertEquals(listOf("toggle \$1 x"), fake.calls.filter { it.startsWith("toggle") })
    }

    @Test fun aFileIsKeptSealedAndNoPlainCopyStays() {
        fake.timelines["!a"] = mutableListOf(
            matrixItem("\$1", kind = MatrixKind.FILE).copy(file = MatrixFile(MediaKind.FILE, "a.txt", "text/plain", 12, "{source}")),
        )
        val path = source.fetch("!a \$1")
        assertTrue(path.endsWith(Vault.SUFFIX))
        assertEquals("file content", Vault.open(context, File(path)).stream().use { it.readBytes() }.toString(Charsets.UTF_8))
        assertEquals(path, source.fetch("!a \$1"))
        assertEquals(1, fake.calls.count { it.startsWith("download") })
        assertEquals(emptyList<File>(), File(dir, "plain").walk().filter { it.isFile }.toList())
    }

    @Test fun aFileIsSentUnderItsNameAndTheCopyGoes() {
        val from = File(context.cacheDir, "out.txt").apply { writeText("payload") }
        assertEquals("!a \$file", source.sendFile("!a", from.path, MediaKind.FILE, "text/plain", "note.txt"))
        assertTrue("sendFile note.txt payload" in fake.calls)
        assertEquals(emptyList<File>(), File(dir, "plain").walk().filter { it.isFile }.toList())
        from.delete()
    }

    @Test fun onlyWhatPushRulesPointAtNotifiesAndNotFromAMutedRoom() {
        fake.roomsNow.add(matrixRoom("!a"))
        fake.roomsNow.add(matrixRoom("!m", muted = true))
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1"))
        fake.timelines["!m"] = mutableListOf(matrixItem("\$2"))
        fake.listener.notification("!a", "\$1")
        fake.listener.notification("!m", "\$2")
        fake.listener.timelineChanged("!a")
        assertEquals(listOf(true, false, false), told().filter { it.type == "message" }.map { it.notify })
    }

    /** Each open timeline holds listeners and memory: a room that only notified keeps none. */
    @Test fun aNotificationLeavesNoTimelineOpen() {
        fake.roomsNow.add(matrixRoom("!a"))
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1"))
        fake.listener.notification("!a", "\$1")
        assertEquals(listOf(true), told().filter { it.type == "message" }.map { it.notify })
        // What the notification then reads of it.
        assertEquals("hi", source.arrived("!a", "!a \$1")?.body)
        assertEquals(emptySet<String>(), fake.opened)
    }

    @Test fun aNewIdentityPutsOneLineInTheThread() {
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1", at = 5))
        fake.listener.identityChanged("!a", "@alice:test")
        fake.listener.identityChanged("!a", "@alice:test")
        source.idle()
        val lines = source.messages("!a", 0).filter { it.notice == "key-changed" }
        assertEquals(1, lines.size)
        assertTrue("Alice" in lines[0].body)
        assertFalse(lines[0].actions.reply)
    }

    /** The slot's next login may be another user's: the lines name people of the last one. */
    @Test fun aWipedSlotKeepsNoLinesAboutPeople() {
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1", at = 5))
        fake.listener.identityChanged("!a", "@alice:test")
        source.idle()
        assertEquals(1, source.messages("!a", 0).count { it.notice == "key-changed" })
        session.logOut()
        session.finish(session.begin("http://server"))
        assertEquals(0, source.messages("!a", 0).count { it.notice == "key-changed" })
    }

    /** The list is read on the source's thread and on the screens': a slow read must not put the old one back. */
    @Test fun aSlowReadOfTheRoomsDoesNotOverwriteALaterOne() {
        val hold = AtomicBoolean()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : MatrixGateway by fake {
            override fun rooms(): List<MatrixRoom> {
                val listed = fake.rooms()
                if (hold.compareAndSet(true, false)) {
                    reading.countDown()
                    release.await(20, TimeUnit.SECONDS)
                }
                return listed
            }
        }
        val other = MatrixSession(context, File(dir, "slow")) { slow }
        other.finish(other.begin("http://server"))
        val source = MatrixSource(other, "matrix")
        try {
            fake.roomsNow.add(matrixRoom("!a", invite = true))
            hold.set(true)
            fake.listener.roomsChanged()
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            fake.roomsNow[0] = matrixRoom("!a")
            val accepting = thread { source.acceptRequest("!a") }
            accepting.join(1000)
            release.countDown()
            accepting.join(5000)
            source.idle()
            assertFalse(source.chats().single().request)
        } finally {
            release.countDown()
            source.close()
        }
    }

    @Test fun aTryAskedForAsTheConnectorClosesIsNotAFailure() {
        repeat(1000) { attempt ->
            val connector = MatrixConnector(session, {})
            val start = CountDownLatch(1)
            var failed: Throwable? = null
            val asking = thread { start.await(); runCatching { connector.now() }.onFailure { failed = it } }
            val closing = thread { start.await(); connector.close() }
            start.countDown()
            asking.join()
            closing.join()
            failed?.let { throw AssertionError("at try $attempt", it) }
        }
    }

    @Test fun withReadReceiptsOffOnlyTheOwnersDevicesLearnWhatWasRead() {
        val settings = AppSettings(context)
        MatrixAccounts.useForTests { _, _, _ -> fake }
        try {
            MatrixAccounts.session(context, "matrix").let { it.finish(it.begin("http://server")) }
            val made = MatrixAccounts.source(context, "matrix") {}
            settings.matrixReadReceipts = false
            made.markRead("!a")
            settings.matrixReadReceipts = true
            made.markRead("!a")
            assertTrue("${fake.calls}", "read !a private=true" in fake.calls && "read !a private=false" in fake.calls)
        } finally {
            settings.clear()
            MatrixAccounts.session(context, "matrix").logOut()
            MatrixAccounts.useForTests(null)
        }
    }

    @Test fun retryOfAFileSendsItAgainAndNeverItsCaptionAsText() {
        fake.timelines["!a"] = mutableListOf(
            matrixItem("txn1", "", own = true, kind = MatrixKind.FILE)
                .copy(status = "failed", file = MatrixFile(MediaKind.FILE, "note.txt", "text/plain", 7, "{}")),
        )
        assertEquals("!a txn1", source.retry("!a txn1"))
        assertEquals(emptyList<Pair<String, String>>(), fake.sent)
        assertTrue("retry !a txn1" in fake.calls)
    }

    @Test fun aLoginTheServerEndedStopsTheClientAndKeepsTheChatList() {
        fake.roomsNow.add(matrixRoom("!a"))
        assertEquals(1, source.chats().size)
        fake.listener.signedOut(false)
        eventually { assertTrue("${fake.calls}", "close" in fake.calls && session.gateway == null) }
        fake.listener.roomsChanged()
        source.idle()
        assertEquals(1, source.chats().size)
    }

    @Test fun aSignInWhoseSyncDoesNotStartIsKeptAndStartedAgain() {
        session.logOut()
        fake.calls.clear()
        fake.startFails = 1
        session.finish(session.begin("http://server"))
        assertTrue(session.kept)
        eventually { assertEquals("${fake.calls}", 2, synchronized(fake.calls) { fake.calls.count { it == "start" } }) }
        assertTrue(session.loggedIn)
    }

    /** A process that was killed while a file was being sent or fetched left it there, decrypted. */
    @Test fun plainCopiesLeftByAnEarlierRunAreDeleted() {
        val left = File(dir, "plain/earlier/secret.txt").apply { parentFile!!.mkdirs(); writeText("plain") }
        MatrixSource(session, "matrix").close()
        assertTrue(!left.exists())
    }

    @Test fun readingRequestsAndGroups() {
        source.markRead("!a")
        fake.roomsNow.add(matrixRoom("!b", invite = true))
        source.deleteRequest("!b")
        assertTrue("read !a private=false" in fake.calls && "reject !b" in fake.calls)
        fake.fails = "no answer"
        val failed = assertThrows(IllegalStateException::class.java) { source.createGroup("g", listOf("@x:test")) }
        assertTrue(failed.groupMaybeCreated())
    }

    @Test fun aLoginTheServerEndedStopsAndIsNotTriedAgain() {
        fake.listener.signedOut(false)
        assertEquals(listOf("state"), told().map { it.type })
        assertEquals(MatrixSession.HARD, source.state().stopped)
        assertFalse(source.canStartChat())
        assertThrows(IllegalStateException::class.java) { source.send("!a", "x") }
        session.close()
        fake.calls.clear()
        session.resume()
        source.reconnect()
        assertEquals(emptyList<String>(), fake.calls)
    }

    @Test fun theLoginIsKeptSealedRenewedAndResumed() {
        fake.listener.savedChanged(fake.login.copy(accessToken = "access-2"))
        val file = File(dir, "session" + Vault.SUFFIX)
        assertFalse("access-2" in file.readBytes().toString(Charsets.ISO_8859_1))
        session.close()
        val again = FakeMatrix()
        MatrixSession(context, dir) { again }.resume()
        assertEquals(listOf("restore access-2", "start"), again.calls)
    }

    @Test fun logoutRemovesEverythingEvenWhenTheServerCannotBeTold() {
        // The server already ended the login, or is gone: the account must still be removable.
        fake.fails = "offline"
        assertFalse("not confirmed", session.logOut())
        assertFalse(File(dir, "session" + Vault.SUFFIX).exists())
        assertFalse(session.loggedIn)
    }

    @Test fun aLogoutTheServerTookIsConfirmed() {
        assertTrue(session.logOut())
        assertTrue("logout" in fake.calls)
    }

    @Test fun anUnverifiedLoginIsToldToVerifyOnlyWhenThatIsWhatStopsIt() {
        fake.roomsNow.add(matrixRoom("!a"))
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1"))
        fake.refuses = "encryption failed"
        fake.trustNow = MatrixTrust(false, MatrixTrust.Recovery.ON, otherDevices = true)
        val words = context.getString(R.string.matrix_verify_first)
        assertEquals(words, assertThrows(IllegalStateException::class.java) { source.send("!a", "yo") }.message)
        assertEquals(words, assertThrows(IllegalStateException::class.java) { source.reply("!a \$1", "yo") }.message)
        fake.trustNow = MatrixTrust(true, MatrixTrust.Recovery.ON, otherDevices = true)
        assertEquals("encryption failed", assertThrows(IllegalStateException::class.java) { source.send("!a", "yo") }.message)
    }

    @Test fun aFileThatIsNotSentYetCanBeTakenBack() {
        val file = MatrixFile(MediaKind.FILE, "a.txt", "text/plain", 1, "{}")
        fake.timelines["!a"] = mutableListOf(
            matrixItem("txn1", "", own = true, kind = MatrixKind.FILE).copy(status = "pending", file = file),
            matrixItem("txn2", "", own = true, kind = MatrixKind.FILE).copy(status = "failed", file = file),
        )
        val both = source.messages("!a", 0)
        assertTrue(both.all { it.actions.unsend && !it.actions.reply && !it.actions.react })
        both.forEach { source.unsend(it.id) }
        assertEquals(listOf("abandon !a txn1", "abandon !a txn2"), fake.calls.filter { "abandon" in it || "redact" in it })
        // It went out while the owner was asked: nothing was taken back, and that is said.
        fake.abandons = false
        assertEquals(
            context.getString(R.string.matrix_already_sent),
            assertThrows(IllegalStateException::class.java) { source.unsend(both[0].id) }.message,
        )
    }

    /** Read on another device before the SDK ever counted it: no room update comes to say so. */
    @Test fun aRoomKeptUnreadByANotificationIsReadAgainByItself() {
        source.close()
        session = MatrixSession(context, dir) { fake }.also { it.resume() }
        source = MatrixSource(session, "matrix", newsMS = 500)
        fake.roomsNow.add(matrixRoom("!a"))
        fake.timelines["!a"] = mutableListOf(matrixItem("\$1"))
        fake.listener.notification("!a", "\$1")
        source.idle()
        assertTrue(source.chats().single().unread)
        until { !source.chats().single().unread }
    }

    @Test fun aRoomWhoseEncryptionIsNotKnownSaysSo() {
        fake.roomsNow.add(matrixRoom("!a").copy(encrypted = false, encryptionUnknown = true))
        assertTrue(source.chats().single().encryptionUnknown)
    }

    /** The process started again: a session over the same directory, which has to restore. */
    private fun restarted(pauseMS: Long): MatrixSource {
        source.close()
        fake.calls.clear()
        session = MatrixSession(context, dir) { fake }
        source = MatrixSource(session, "matrix", firstPauseMS = pauseMS)
        source.emit = { synchronized(events) { events.add(parseEvent(it)) } }
        return source
    }

    private fun tries() = synchronized(fake.calls) { fake.calls.count { it.startsWith("restore") } }

    private fun until(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!what()) {
            check(System.currentTimeMillis() < end) { "not in time: ${fake.calls}" }
            Thread.sleep(20)
        }
    }

    @Test fun aServerOutOfReachIsTriedAgainMoreAndMoreRarelyUntilItAnswers() {
        fake.unreachable = 1000
        restarted(pauseMS = 100).connect()
        until { source.state().reconnectable }
        assertEquals(Halts.MATRIX_UNREACHED, source.state().stopped)
        // At 0, 100, 300, 700 and 1500 ms: a tight loop would have made hundreds.
        Thread.sleep(1000)
        assertTrue("${tries()}", tries() in 3..5)
        fake.unreachable = 0
        until { session.loggedIn }
        assertEquals(SourceState(), source.state())
        assertEquals(2, told().count { it.type == "state" })
    }

    @Test fun comingToTheFrontTriesAtOnce() {
        // Two: the first try, and the one that hearing of the network adds.
        fake.unreachable = 2
        restarted(pauseMS = 600_000).connect()
        until { tries() == 2 && source.state().reconnectable }
        source.foreground(true)
        until { session.loggedIn }
    }

    @Test fun aLoginTheServerEndedIsNeverTriedAgain() {
        fake.listener.signedOut(soft = false)
        restarted(pauseMS = 20).connect()
        Thread.sleep(300)
        source.foreground(true)
        source.reconnect()
        assertEquals(0, tries())
        assertEquals(SourceState(stopped = MatrixSession.HARD), source.state())
    }
}
