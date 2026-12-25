package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.not
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Moving a profile in from the old app's export, over a fake core that keeps what the real one was seen to do: a
 * database that opens with one key only, `.bak` copies beside it, and nothing of it started.
 */
class SimplexMoveTest {
    @get:Rule val permission = notifications()

    private val cores = mutableListOf<FakeSx>()

    /** The key the database in the incoming folder opens with, null while there is none. */
    private var databaseKey: String? = null
    private var importFails: String? = null
    private var newer = false

    private val archive = File(context.cacheDir, "simplex-export.zip")
    private val slot = "simplex"
    private val incoming get() = File(context.filesDir, "$slot.incoming")
    private val incomingKey get() = File(context.filesDir, "$slot.incoming.key")
    private val dir get() = Accounts.dir(context, slot)

    @Before
    fun add() {
        wipeAccounts(NetworkKind.SIMPLEX)
        Engine.reset()
        Engine.open = { _, listener -> FakeEngineApi().also { it.listener = listener } }
        Simplex.testCore = { FakeSx(user = File(dir, "sx_chat.db").exists()).also { cores += it } }
        Simplex.testImport = ::importCore
        Accounts.mark(context, slot)
        zip("simplex_v1_chat.db", "simplex_v1_agent.db", "simplex_v1_files/photo.jpg")
    }

    @After
    fun remove() {
        Engine.reset()
        wipeAccounts(NetworkKind.SIMPLEX)
        archive.delete()
        Simplex.testCore = null
        Simplex.testImport = null
    }

    private fun zip(vararg names: String) {
        ZipOutputStream(archive.outputStream()).use { out ->
            for (name in names) {
                out.putNextEntry(ZipEntry(name))
                out.write("content of $name".toByteArray())
                out.closeEntry()
            }
        }
    }

    /** What the download of a link does: null for a file that arrives. */
    private var downloadFails: String? = null
    private var downloadHangs = false

    /** The profile made only to download with, which the real core runs like any other. */
    private fun temporaryCore(): SxTransport {
        val core = FakeSx(user = false).also { cores += it }
        core.on("/_download") { command ->
            val (user, link, path) = command.removePrefix("/_download ").split(" ")
            assertEquals("1" to LINK, user to link)
            assertTrue(path.startsWith(incoming.path))
            val transfer = JSONObject().put("fileId", 4)
            fun event(type: String) = core.emit(JSONObject().put("type", type).put("rcvFileTransfer", transfer))
            if (!downloadHangs) Thread {
                core.emit(
                    JSONObject().put("type", "rcvFileProgressXFTP").put("receivedSize", 1).put("totalSize", 2)
                        .put("rcvFileTransfer", transfer),
                )
                if (downloadFails != null) return@Thread event("rcvFileError")
                archive.copyTo(File(path), overwrite = true)
                event("rcvStandaloneFileComplete")
            }.start()
            JSONObject().put("type", "rcvStandaloneFileCreated").put("rcvFileTransfer", transfer)
        }
        return core
    }

    private fun importCore(path: String, key: String): SxTransport {
        if ("/link/" in path) return temporaryCore()
        if (newer) throw SxOpenError("errorMigration")
        val database = File(path + "_chat.db")
        if (database.exists() && key != databaseKey) throw SxOpenError("errorNotADatabase")
        database.parentFile!!.mkdirs()
        if (!database.exists()) {
            database.writeText("empty")
            databaseKey = key
        }
        val core = FakeSx().also { cores += it }
        core.on("/_db import") { command ->
            val asked = JSONObject(command.removePrefix("/_db import "))
            assertTrue(File(asked.getString("archivePath")).isFile)
            assertTrue(asked.getString("parentTempDirectory").startsWith(incoming.path))
            File(path + "_chat.db.bak").writeText("empty")
            database.writeText("theirs")
            File(path + "_agent.db").writeText("theirs")
            databaseKey = THEIRS
            importFails?.let { throw SxError("exception", it) }
            SxFixtures.result("archiveImported")
        }
        core.on("/_db encryption") { command ->
            val asked = JSONObject(command.removePrefix("/_db encryption "))
            assertEquals(databaseKey, asked.getString("currentKey"))
            File(path + "_chat.db.bak").writeText("theirs, under their passphrase")
            databaseKey = asked.getString("newKey")
            JSONObject().put("type", "cmdOk")
        }
        core.on("/u") { SxFixtures.result("activeUser") { it.toString().contains("\"moved\"") } }
        core.on("/users") { SxFixtures.result("usersList") { it.toString().contains("\"moved\"") } }
        // A new database: the card the core comes with and its notes, neither of them a chat.
        core.on("/_get chats") { SxFixtures.result("apiChats") { "activeConn" !in it.toString() } }
        return core
    }

    private fun move(space: Long = Long.MAX_VALUE) = SimplexMove(context, slot) { space }

    private fun SimplexMove.read() = archive.inputStream().use { read(it, archive.length()) }

    private fun nothingLeft() {
        assertFalse(incoming.exists())
        assertFalse(incomingKey.exists())
    }

    private fun failsWith(fault: SxMoveFault, what: () -> Unit) =
        assertEquals(fault, assertThrows(SxMoveError::class.java) { what() }.fault)

    private fun left() = incoming.walk().filter { it.isFile }.map { it.name }.toList()

    @Test
    fun whatArrivedIsShownAndNothingIsStartedOrLeftLyingAbout() {
        openEngine()
        val move = move()
        move.read()
        assertFalse(left().toString(), left().any { it.endsWith(".zip") || it.endsWith(".bak") })
        val arrived = move.unlock(THEIRS)
        // The answers of the real core to a moved database: one profile, and no chat of its own.
        assertEquals(SxArrived("moved", chats = 0, others = emptyList(), missing = 0), arrived)
        assertFalse(left().toString(), left().any { it.endsWith(".zip") || it.endsWith(".bak") })
        assertTrue(cores.none { core -> core.commands.any { it.startsWith("/_start") } })

        Engine.moveInSimplex(context, move)
        nothingLeft()
        assertEquals("theirs", File(dir, "sx_chat.db").readText())
        assertTrue(File(context.filesDir, "$slot.key").isFile)
        assertTrue(Accounts.isAdded(context, slot))
        // In its place, and still not started: the owner has not said that the old app is done with.
        val session = session()
        session.idle()
        assertEquals(SxPhase.MOVED, session.state.phase)
        assertFalse(started())
        session.confirmMove()
        eventually { assertTrue(started()) }
    }

    /** The empty account's core is closed before the files are put in place, and that can take seconds. */
    @Test
    fun aSlowCloseOfTheEmptyAccountHoldsNothingElse() {
        openEngine()
        val empty = session()
        empty.idle()
        val move = move()
        move.read()
        move.unlock(THEIRS)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val before = empty.closing
        empty.closing = {
            closing.countDown()
            release.await(20, TimeUnit.SECONDS)
            before()
        }
        val api = Engine.api(context)
        val moving = thread { Engine.moveInSimplex(context, move) }
        assertTrue(closing.await(5, TimeUnit.SECONDS))
        val again: Thread
        try {
            val read = thread { Engine.inbox(api) }
            read.join(3000)
            assertFalse("waited for the close", read.isAlive)
            // Adding it meanwhile would open the files that are about to be replaced.
            again = thread { Engine.addAccount(context, slot) }
            again.join(1000)
            assertTrue(again.isAlive)
        } finally {
            release.countDown()
        }
        moving.join(10_000)
        again.join(5000)
        assertFalse(moving.isAlive || again.isAlive)
        assertEquals("theirs", File(dir, "sx_chat.db").readText())
        assertEquals(1, Engine.others.count { it.network == slot })
        // What the new account told is dealt with before the next test: handled later, it would open its session.
        val session = session()
        session.idle()
        assertEquals(SxPhase.MOVED, session.state.phase)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun session(): SimplexSession {
        var found: SimplexSession? = null
        Engine.read(context, { api -> Engine.inbox(api).sources.filterIsInstance<SimplexSource>().first { it.network == slot } }) {
            found = it.getOrThrow().session
        }
        eventually { checkNotNull(found) }
        return found!!
    }

    private fun started() = cores.any { core -> core.commands.any { it == "/_start main=on" } }

    /** The owner is in the old app, and Android ends Pigeon meanwhile: what arrived is still there to be confirmed. */
    @Test
    fun aMovedProfileThatWaitsToBeConfirmedSurvivesARestart() {
        openEngine()
        val move = move()
        move.read()
        move.unlock(THEIRS)
        Engine.moveInSimplex(context, move)
        // The screen that brought it is long gone.
        move.discard()
        Engine.reset()
        openEngine()
        val session = session()
        session.idle()
        assertEquals(SxPhase.MOVED, session.state.phase)
        assertEquals("moved", session.moved?.name)
        assertEquals("theirs", File(dir, "sx_chat.db").readText())
        assertFalse(started())
    }

    /** Stopped between putting the key and the database in place: the next start finishes it. */
    @Test
    fun aStopWhileTheProfileIsPutInPlaceLosesNothing() {
        val move = move()
        move.read()
        move.unlock(THEIRS)
        dir.deleteRecursively()
        // As [SimplexMove.install] leaves the folder before it renames anything.
        File(incoming, "added").createNewFile()
        File(incoming, "conditions").writeText("accepted")
        File(incoming, "moved").writeText("""{"name":"moved","chats":0,"others":[],"missing":0}""")
        assertTrue(incomingKey.renameTo(File(context.filesDir, "$slot.key")))
        openEngine()
        session()
        nothingLeft()
        assertEquals("theirs", File(dir, "sx_chat.db").readText())
        assertTrue(File(context.filesDir, "$slot.key").isFile)
    }

    /** A turn of the phone or a change of its theme makes the screen anew: the move goes on. */
    @Test
    fun aScreenMadeAnewKeepsTheMove() {
        screen().use {
            eventually { onView(withId(R.id.sx_accept)).perform(scrollTo(), click()) }
            it.onActivity { screen -> screen.picked(android.net.Uri.fromFile(archive)) }
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo()).check(matches(isDisplayed())) }
            it.recreate()
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo(), replaceText(THEIRS)) }
            onView(withId(R.id.sx_unlock)).perform(scrollTo(), click())
            eventually { onView(withText(R.string.sx_move_stop_old)).perform(scrollTo()).check(matches(isDisplayed())) }
            it.recreate()
            eventually { onView(withId(R.id.sx_move_stopped)).perform(scrollTo(), click()) }
            assertFalse(started())
            onView(withId(R.id.sx_move_start)).perform(scrollTo(), click())
            eventually { assertTrue(started()) }
        }
        nothingLeft()
    }

    @Test
    fun aMovedProfileIsRemovedOnlyWhenAskedAgain() {
        screen().use {
            eventually { onView(withId(R.id.sx_accept)).perform(scrollTo(), click()) }
            it.onActivity { screen -> screen.picked(android.net.Uri.fromFile(archive)) }
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo(), replaceText(THEIRS)) }
            onView(withId(R.id.sx_unlock)).perform(scrollTo(), click())
            eventually { onView(withId(R.id.sx_move_cancel)).perform(scrollTo(), click()) }
            eventually { onView(withText(R.string.sx_move_undo_ask)).inRoot(isDialog()).check(matches(isDisplayed())) }
            assertTrue(File(dir, "sx_chat.db").exists())
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            eventually { assertFalse(dir.exists()) }
        }
        assertFalse(started())
    }

    @Test
    fun aLinkIsDownloadedByAThrowawayProfileAndTakenLikeAFile() {
        val move = move()
        var seen = 0L to 0L
        move.download(LINK, tor = false) { done, total -> seen = done to total }
        assertEquals(1L to 2L, seen)
        assertFalse(left().toString(), left().any { it.endsWith(".zip") })
        assertFalse(File(incoming, "tmp/link").exists())
        assertEquals("moved", move.unlock(THEIRS).name)
        val temporary = cores.first { core -> core.commands.any { it.startsWith("/_download") } }
        assertTrue(temporary.commands.any { it == "/_start main=on" })
        assertTrue(temporary.closed)
        // Only the throwaway profile was ever started.
        assertEquals(1, cores.count { core -> core.commands.any { it.startsWith("/_start") } })
    }

    @Test
    fun aLinkThatIsNoneOrDoesNotDownloadLeavesNothing() {
        failsWith(SxMoveFault.LINK) { move().download("https://example.org/file", tor = false) { _, _ -> } }
        failsWith(SxMoveFault.LINK) { move().download("$LINK and more", tor = false) { _, _ -> } }
        nothingLeft()
        downloadFails = "gone"
        failsWith(SxMoveFault.DOWNLOAD) { move().download(LINK, tor = false) { _, _ -> } }
        nothingLeft()
    }

    @Test
    fun aDownloadCanBeStopped() {
        downloadHangs = true
        val move = move()
        var failed: Throwable? = null
        val running = Thread { failed = runCatching { move.download(LINK, tor = false) { _, _ -> } }.exceptionOrNull() }
        running.start()
        eventually { assertTrue(cores.any { core -> core.commands.any { it.startsWith("/_download") } }) }
        move.stop()
        running.join(10_000)
        assertTrue(failed.toString(), failed is SxMoveError)
        nothingLeft()
    }

    /** The owner left while the core was at work, came back and chose the file again. */
    @Test
    fun aMoveThatWasLeftDoesNotTakeTheNextOneWithIt() {
        val first = move()
        val second = move()
        val reading = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val slow = object : java.io.FilterInputStream(archive.inputStream()) {
            override fun read(into: ByteArray, from: Int, length: Int): Int {
                reading.countDown()
                go.await(20, java.util.concurrent.TimeUnit.SECONDS)
                return super.read(into, from, length)
            }
        }
        val one = Thread { runCatching { slow.use { first.read(it, archive.length()) } } }.apply { start() }
        reading.await()
        first.stop()
        var failed: Throwable? = null
        val two = Thread { failed = runCatching { second.read() }.exceptionOrNull() }.apply { start() }
        Thread.sleep(300)
        go.countDown()
        one.join(10_000)
        two.join(10_000)
        first.discard()
        // The fake core makes a missing database anew, so unlocking alone would not show the loss.
        assertEquals("theirs", File(incoming, Simplex.DATABASE + "_chat.db").readText())
        assertEquals(null, failed)
        assertEquals("moved", second.unlock(THEIRS).name)
        second.discard()
        nothingLeft()
    }

    /** The core that downloads keeps the way it began with, so the switch cannot promise another. */
    @Test
    fun torCannotBeSwitchedDuringADownload() {
        downloadHangs = true
        screen().use {
            eventually { onView(withId(R.id.sx_accept)).perform(scrollTo(), click()) }
            onView(withId(R.id.sx_tor)).check(matches(isEnabled()))
            onView(withId(R.id.sx_move_link)).perform(scrollTo(), replaceText(LINK))
            onView(withId(R.id.sx_move_download)).perform(scrollTo(), click())
            eventually { onView(withId(R.id.sx_tor)).check(matches(not(isEnabled()))) }
        }
        eventually { nothingLeft() }
    }

    @Test
    fun aPastedMigrationLinkIsTakenOnTheScreen() {
        screen().use {
            eventually { onView(withId(R.id.sx_accept)).perform(scrollTo(), click()) }
            onView(withId(R.id.sx_move_link)).perform(scrollTo(), replaceText(LINK))
            onView(withId(R.id.sx_move_download)).perform(scrollTo(), click())
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo()).check(matches(isDisplayed())) }
        }
        eventually { nothingLeft() }
    }

    @Test
    fun aWrongPassphraseIsAskedForAgain() {
        val move = move()
        move.read()
        failsWith(SxMoveFault.WRONG_PASSPHRASE) { move.unlock("not it") }
        assertTrue(incoming.isDirectory)
        assertEquals("moved", move.unlock(THEIRS).name)
    }

    @Test
    fun aDamagedArchiveLeavesNothing() {
        // Cut short, without the databases, and one the core cannot read.
        archive.writeBytes(archive.readBytes().copyOf(40))
        failsWith(SxMoveFault.DAMAGED) { move().read() }
        nothingLeft()
        zip("simplex_v1_files/photo.jpg")
        failsWith(SxMoveFault.DAMAGED) { move().read() }
        nothingLeft()
        zip("simplex_v1_chat.db", "simplex_v1_agent.db")
        importFails = "Parsing of archive structure failed"
        failsWith(SxMoveFault.DAMAGED) { move().read() }
        nothingLeft()
    }

    @Test
    fun tooLittleSpaceIsSaidAndLeavesNothing() {
        failsWith(SxMoveFault.NO_SPACE) { move(space = 10).read() }
        nothingLeft()
        // And when the phone fills up all the same, as the core words it.
        importFails = "sx_chat.db: copyFile: permission denied (Disk quota exceeded)"
        failsWith(SxMoveFault.NO_SPACE) { move().read() }
        nothingLeft()
    }

    @Test
    fun aDatabaseFromANewerVersionIsRefused() {
        val move = move()
        move.read()
        newer = true
        failsWith(SxMoveFault.NEWER) { move.unlock(THEIRS) }
        nothingLeft()
    }

    @Test
    fun anImportCutShortIsGoneAtTheNextStartAndTheAccountIsAsItWas() {
        dir.mkdirs()
        val kept = File(dir, "kept").apply { writeText("x") }
        move().read()
        assertTrue(incoming.isDirectory)
        openEngine()
        nothingLeft()
        assertEquals("x", kept.readText())
        assertTrue(Accounts.isAdded(context, slot))
    }

    @Test
    fun aProfileThatIsThereIsNeverReplaced() {
        dir.mkdirs()
        File(dir, "conditions").writeText("done")
        File(dir, "sx_chat.db").writeText("mine")
        openEngine()
        eventually { assertTrue(cores.any { core -> core.commands.any { it == "/_start main=on" } }) }
        val move = move()
        move.read()
        move.unlock(THEIRS)
        assertThrows(IllegalStateException::class.java) { Engine.moveInSimplex(context, move) }
        assertEquals("mine", File(dir, "sx_chat.db").readText())
        move.discard()
        nothingLeft()
    }

    private fun screen() = ActivityScenario.launch<SimplexLoginActivity>(SimplexLoginActivity.intent(context, slot))

    @Test
    fun theOwnerIsToldToStopTheOldAppBeforeAnythingConnects() {
        screen().use {
            eventually { onView(withId(R.id.sx_move)).perform(scrollTo()).check(matches(not(isEnabled()))) }
            onView(withId(R.id.sx_accept)).perform(scrollTo(), click())
            shows(context.getString(R.string.sx_move_note))
            it.onActivity { screen -> screen.picked(android.net.Uri.fromFile(archive)) }
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo(), replaceText("not it")) }
            onView(withId(R.id.sx_unlock)).perform(scrollTo(), click())
            shows(context.getString(R.string.sx_move_wrong_passphrase))
            onView(withId(R.id.sx_passphrase)).perform(scrollTo(), replaceText(THEIRS))
            onView(withId(R.id.sx_unlock)).perform(scrollTo(), click())
            eventually { onView(withText(R.string.sx_move_stop_old)).perform(scrollTo()).check(matches(isDisplayed())) }
            onView(withId(R.id.sx_move_start)).perform(scrollTo()).check(matches(not(isEnabled())))
            assertTrue(cores.none { core -> core.commands.any { it.startsWith("/_start") } })
            onView(withId(R.id.sx_move_stopped)).perform(scrollTo(), click())
            onView(withId(R.id.sx_move_start)).perform(scrollTo(), click())
            eventually { assertTrue(cores.any { core -> core.commands.any { it == "/_start main=on" } }) }
        }
        nothingLeft()
    }

    /** As after the picker when Android made the screen anew: the answer comes before the account is read. */
    @Test
    fun aFileChosenBeforeTheScreenIsReadyIsTakenOnceItIs() {
        Engine.open = { _, listener ->
            Thread.sleep(3000)
            FakeEngineApi().also { it.listener = listener }
        }
        screen().use {
            it.onActivity { screen -> screen.picked(android.net.Uri.fromFile(archive)) }
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo()).check(matches(isDisplayed())) }
        }
    }

    @Test
    fun leavingTheScreenDropsTheImport() {
        screen().use {
            eventually { onView(withId(R.id.sx_accept)).perform(scrollTo(), click()) }
            it.onActivity { screen -> screen.picked(android.net.Uri.fromFile(archive)) }
            eventually { onView(withId(R.id.sx_passphrase)).perform(scrollTo()).check(matches(isDisplayed())) }
        }
        eventually { nothingLeft() }
    }

    private companion object {
        const val THEIRS = "their passphrase"
        const val LINK = "simplex:/file#/?v=2-3&data=x"
    }
}
