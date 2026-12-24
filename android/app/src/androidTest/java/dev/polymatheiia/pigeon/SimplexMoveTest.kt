package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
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
        wipeSimplex()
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
        wipeSimplex()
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

    private fun importCore(path: String, key: String): SxTransport {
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
        eventually { assertTrue(cores.any { core -> core.commands.any { it == "/_start main=on" } }) }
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
    }
}
