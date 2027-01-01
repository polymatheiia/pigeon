package dev.polymatheiia.pigeon

import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import dev.polymatheiia.pigeon.mobile.Mobile
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.not
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * A profile's way into the backup folder and back, over the real engine library's sealing and a core that keeps what
 * the real one was seen to do: a database that opens with one key only, messages it reads and deletes only once it is
 * started, and an export of what is in the database then. What the real core does with these commands is not shown here.
 */
class SimplexBackupTest {
    @get:Rule val permission = notifications()

    private val slot = "simplex"
    private val dir get() = Accounts.dir(context, slot)
    private val filesFolder get() = File(dir, SimplexSession.FILES)
    private val work get() = File(context.filesDir, "$slot.backup")
    private val docs = MemoryDocuments()
    private val world = SxWorld()
    private val key = ByteArray(32)

    @Before
    fun setUp() {
        clean()
        Engine.open = { _, listener -> FakeEngineApi().also { it.listener = listener } }
        Simplex.testCore = { world.open(File(Accounts.dir(context, it), Simplex.DATABASE).path, Simplex.key(context, it)) }
        Simplex.testImport = world::open
        Backup.folderFactory = { _, _ -> SafFolder(docs) }
        Backup.extras = { emptyMap() }
        BackupSettings(context).configure("content://tree/backup", System.currentTimeMillis())
        val made = File(context.cacheDir, "sx-engine").apply { deleteRecursively() }
        val engine = openRealEngine(made, ByteArray(32) { 3 }, ByteArray(32) { 3 }) {}
        try {
            engine.backupSetup(SafFolder(docs), PASS).copyInto(key)
        } finally {
            engine.close()
            made.deleteRecursively()
        }
        Backup.keyStore(context).save(key)
        // Late work of the test before may have opened a session since [clean], one without the account: the reset
        // drops it, and the hold keeps another from opening before the account is marked.
        synchronized(Engine) {
            Engine.reset()
            Accounts.mark(context, slot)
        }
    }

    @After
    fun tearDown() {
        world.beforeExport = null
        world.beforeStart = null
        SimplexSession.exportWaitMS = 10 * 60 * 1000L
        SimplexSession.retryDelaysMS = listOf(5_000L, 30_000L, 5 * 60_000L, 30 * 60_000L)
        Engine.reset()
        clean()
        BackupSettings(context).clear()
        Backup.keyStore(context).delete()
        TestHooks.resetAll()
        Backup.unschedule(context)
        Simplex.testCore = null
        Simplex.testImport = null
    }

    private fun clean() {
        wipeAccounts(NetworkKind.SIMPLEX)
        for (name in Accounts.slots(NetworkKind.SIMPLEX)) SimplexBackup.clear(context, name)
        Engine.reset()
    }

    /** A profile with a message that stays, one that disappears, its file, and a reply that quotes it. */
    private fun profile(users: Int = 1) {
        dir.mkdirs()
        filesFolder.mkdirs()
        File(filesFolder, "kept.bin").writeText("KEPT-FILE")
        File(filesFolder, "note.bin").writeText("NOTE-FILE")
        File(filesFolder, "gone.bin").writeText("GONE-FILE")
        File(filesFolder, "orphan.bin").writeText("ORPHAN-FILE")
        File(dir, "conditions").writeText("done")
        val database = File(dir, Simplex.DATABASE + "_chat.db")
        val databaseKey = Simplex.key(context, slot)
        world.write(
            database, databaseKey,
            SxWorld.state(
                users,
                message(1, "stays", file = "kept.bin"),
                message(2, "VANISHING", file = "gone.bin", timed = "2030-01-01T00:00:00Z"),
                message(3, "reply to it", quotes = 2),
                message(4, "OVER", timed = "2020-01-01T00:00:00Z"),
                // Came late, as a group's history does: the newest number and the oldest time.
                message(9, "LATE", timed = "2030-01-01T00:00:00Z", at = "2026-01-01T00:00:00Z"),
                // A note to self, with its file.
                message(5, "a note", file = "note.bin").put("chat", local()),
            ),
        )
        File(dir, Simplex.DATABASE + "_agent.db").writeText("agent")
    }

    private fun message(
        id: Long, text: String, file: String? = null, timed: String? = null, quotes: Long? = null,
        at: String = "2026-12-24T10:20:35Z",
    ): JSONObject {
        val item = SxFixtures.item(id, text, at = at)
        if (timed != null) item.getJSONObject("meta").put("itemTimed", JSONObject().put("ttl", 3600).put("deleteAt", timed))
        if (file != null) {
            item.put(
                "file",
                JSONObject().put("fileId", id).put("fileName", file).put("fileSize", 9)
                    .put("fileSource", JSONObject().put("filePath", file)).put("fileStatus", JSONObject().put("type", "rcvComplete")),
            )
        }
        if (quotes != null) item.put("quotedItem", JSONObject().put("itemId", quotes).put("content", JSONObject().put("type", "text").put("text", "VANISHING")))
        return item
    }

    /** The chat of the notes, as a real core lists it. */
    private fun local(): JSONObject = SxFixtures.result("apiChats").getJSONArray("chats").let { list ->
        (0 until list.length()).map { list.getJSONObject(it).getJSONObject("chatInfo") }.first { it.getString("type") == "local" }
    }

    private fun session(): SimplexSession {
        // The result is taken apart here: thrown on the main thread it would end the whole run.
        var found: Result<SimplexSession>? = null
        Engine.read(context, { api -> Engine.inbox(api).sources.filterIsInstance<SimplexSource>().first { it.network == slot } }) {
            found = it.map { source -> source.session }
        }
        eventually { checkNotNull(found) }
        return found!!.getOrThrow()
    }

    private fun source(): SimplexSource {
        // The result is taken apart here: thrown on the main thread it would end the whole run.
        var found: Result<SimplexSource>? = null
        Engine.read(context, { api -> Engine.inbox(api).sources.filterIsInstance<SimplexSource>().first { it.network == slot } }) {
            found = it
        }
        eventually { checkNotNull(found) }
        return found!!.getOrThrow()
    }

    private fun ready(): SimplexSession {
        openEngine()
        return session().also { eventually { assertEquals(SxPhase.READY, it.state.phase) } }
    }

    private fun backUp(): String? {
        var out: String? = "unset"
        Thread { out = Backup.runNow(context) }.apply {
            start()
            join(60_000)
        }
        return out
    }

    /** Takes the profile off the phone, as a lost one would be. */
    private fun lose() {
        // In one hold, so that late work cannot open a session while the account is not marked.
        synchronized(Engine) {
            Engine.reset()
            wipeAccounts(NetworkKind.SIMPLEX)
            Accounts.mark(context, slot)
        }
        world.cores.clear()
    }

    private fun restore(): SimplexMove {
        // The screen offers it once the account is seen to have no profile.
        val empty = session()
        eventually { assertEquals(SxPhase.NEEDS_PROFILE, empty.state.phase) }
        val move = SimplexMove(context, slot)
        move.restore(SafFolder(docs), PASS, slot)
        Engine.moveInSimplex(context, move)
        return move
    }

    private fun texts() = source().messages("@2", 0, "").map { it.body }

    private fun restoredDatabase() = File(dir, Simplex.DATABASE + "_chat.db").readText()

    private fun sent(prefix: String) = world.cores.flatMap { core -> core.commands.filter { it.startsWith(prefix) } }

    private fun assertNothingStaged() {
        assertFalse("work folder left", work.exists())
        assertFalse(File(context.filesDir, "$slot.incoming").exists())
    }

    @Test
    fun aRunLeavesDisappearingMessagesOutAndTheChatRunningAgain() {
        profile()
        ready()
        assertNull(backUp())
        assertNothingStaged()
        // The account itself keeps everything, and is running.
        assertTrue("VANISHING" in restoredDatabase())
        val live = world.cores.first()
        assertEquals("/_start main=on", live.commands.last { it.startsWith("/_st") })
        // The copy that was cleaned reached no server.
        val scratch = world.cores.filter { core -> core.commands.any { it.startsWith("/_delete item") } }.single()
        assertTrue(scratch.commands.none { it == "/_start main=on" })
        assertTrue(scratch.commands.indexOfFirst { "\"socksProxy\":\":1\"" in it } in 0 until scratch.commands.indexOf("/_start main=off"))
        val all = docs.files.values.joinToString("") { String(it, Charsets.ISO_8859_1) }
        for (word in listOf("VANISHING", "KEPT-FILE", "stays", Simplex.key(context, slot))) assertFalse("readable: $word", word in all)

        lose()
        openEngine()
        restore()
        assertEquals(setOf("kept.bin", "note.bin"), filesFolder.list()!!.toSet())
        val database = restoredDatabase()
        assertTrue("stays" in database)
        for (word in listOf("VANISHING", "OVER", "LATE", "reply to it")) assertFalse("restored: $word", word in database)
        assertNothingStaged()
    }

    @Test
    fun withTheToggleOnTheyAreKeptAndOneWhoseTimeIsOverIsNotShown() {
        profile()
        BackupSettings(context).keepDisappearing = true
        ready()
        assertNull(backUp())
        assertTrue(sent("/_delete item").isEmpty())
        lose()
        openEngine()
        restore()
        assertEquals(setOf("kept.bin", "note.bin", "gone.bin", "orphan.bin"), filesFolder.list()!!.toSet())
        val session = session()
        eventually { assertEquals(SxPhase.RESTORED, session.state.phase) }
        eventually { assertEquals(listOf("stays", "VANISHING", "reply to it", "LATE", "a note"), texts()) }
    }

    @Test
    fun aRestoredProfileReachesNoServerAndTakesNoCommandUntilConfirmed() {
        profile()
        ready()
        assertNull(backUp())
        lose()
        openEngine()
        restore()
        val session = session()
        eventually { assertEquals(SxPhase.RESTORED, session.state.phase) }
        session.idle()
        eventually { assertEquals(listOf("stays", "a note"), texts()) }
        assertTrue(sent("/_start main=on").isEmpty())
        val core = world.cores.last { core -> "/_start main=off" in core.commands }
        assertTrue(core.commands.indexOfFirst { "\"socksProxy\":\":1\"" in it } in 0 until core.commands.indexOf("/_start main=off"))
        for (command in listOf("/_send @2 json []", "/_read chat @2", "/_address 1", "/_connect 1", "/_start main=on", "/_stop")) {
            val refused = runCatching { session.send(command) }.exceptionOrNull() as SxError
            assertEquals(command, SX_NOT_STARTED, refused.type)
        }
        source().markRead("@2")
        assertTrue(sent("/_read").isEmpty())
        // A start of the app changes nothing.
        Engine.reset()
        world.cores.clear()
        openEngine()
        val again = session()
        eventually { assertEquals(SxPhase.RESTORED, again.state.phase) }
        assertTrue(sent("/_start main=on").isEmpty())
        // And the backup of it is not touched while it waits.
        val before = docs.files.values.map { it.toList() }.toSet()
        assertNull(backUp())
        assertEquals(before, docs.files.values.map { it.toList() }.toSet())

        again.confirmRestore(false)
        eventually { assertEquals(SxPhase.READY, again.state.phase) }
        again.idle()
        assertTrue(world.cores.first().closed)
        assertEquals(1, sent("/_start main=on").size)
        assertFalse(world.cores.last().commands.any { it == "/_start main=off" })

        // Asked for by the core, for a contact once.
        val required = SxFixtures.result("contactRatchetSync")
        val live = world.cores.last()
        live.emit(required)
        live.emit(required)
        eventually { assertEquals(listOf("/_sync @3"), live.sent("/_sync")) }
        again.idle()
        assertEquals(1, live.sent("/_sync").size)
    }

    @Test
    fun aProfileThatWasNotRestoredIsNeverSynced() {
        profile()
        val session = ready()
        val live = world.cores.last()
        live.emit(SxFixtures.result("contactRatchetSync"))
        session.idle()
        assertTrue(live.sent("/_sync").isEmpty())
    }

    @Test
    fun aRestoreGoesOnlyIntoAnEmptyAccount() {
        profile()
        ready()
        assertNull(backUp())
        val move = SimplexMove(context, slot)
        move.restore(SafFolder(docs), PASS, slot)
        val before = restoredDatabase()
        assertTrue(runCatching { Engine.moveInSimplex(context, move) }.exceptionOrNull() is IllegalStateException)
        assertEquals(before, restoredDatabase())
        move.discard()
        assertNothingStaged()
    }

    @Test
    fun aProfileThatIsOnThePhoneIsNotRestoredASecondTime() {
        profile()
        ready()
        assertNull(backUp())
        val error = runCatching { SimplexMove(context, "simplex2").restore(SafFolder(docs), PASS, slot) }.exceptionOrNull()
        assertEquals(SxMoveFault.HERE, (error as SxMoveError).fault)
        assertFalse(File(context.filesDir, "simplex2.incoming").exists())
    }

    @Test
    fun aRestoreThatFailsLeavesNothing() {
        profile()
        ready()
        assertNull(backUp())
        lose()
        val wrong = runCatching { SimplexMove(context, slot).restore(SafFolder(docs), "not the passphrase", slot) }.exceptionOrNull()
        assertEquals(SxMoveFault.BACKUP_PASSPHRASE, (wrong as SxMoveError).fault)
        assertNothingStaged()
        world.fail = "/_db import"
        assertTrue(runCatching { SimplexMove(context, slot).restore(SafFolder(docs), PASS, slot) }.isFailure)
        assertNothingStaged()
    }

    /** The account is emptied and given a profile of its own. */
    private fun another() {
        synchronized(Engine) {
            Engine.reset()
            wipeAccounts(NetworkKind.SIMPLEX)
            Accounts.mark(context, slot)
            profile()
        }
        ready()
    }

    private fun stored() = docs.files.mapValues { it.value.toList() }

    /** Cuts short whatever was added to the folder since [before]. */
    private fun damageSince(before: Set<String>) {
        for (id in docs.files.keys - before) docs.files[id] = docs.files.getValue(id).copyOf(3)
    }

    private fun backedUpScopes(): List<String> {
        val staging = File(context.cacheDir, "sx-test")
        return Accounts.slots(NetworkKind.SIMPLEX)
            .filter { runCatching { Mobile.blobsInfo(SafFolder(docs), PASS, it, staging.path) }.getOrDefault("").isNotEmpty() }
    }

    @Test
    fun anotherProfileInTheAccountDoesNotReplaceTheBackup() {
        profile()
        ready()
        assertNull(backUp())
        val before = stored()
        another()
        assertNull(backUp())
        for ((id, content) in before) assertEquals(id, content, stored()[id])
        assertEquals(listOf("simplex", "simplex2"), backedUpScopes())
        assertNothingStaged()
    }

    @Test
    fun withNoScopeLeftAProfileIsNotBackedUpOverAnother() {
        profile()
        ready()
        assertNull(backUp())
        repeat(Accounts.slots(NetworkKind.SIMPLEX).size - 1) {
            another()
            assertNull(backUp())
        }
        another()
        val before = stored()
        assertTrue(backUp()!!.contains("another profile"))
        assertEquals(before, stored())
        assertNothingStaged()
    }

    @Test
    fun aDamagedBackupIsLeftAsItIsAndANewOneMade() {
        profile()
        ready()
        val empty = docs.files.keys.toSet()
        assertNull(backUp())
        damageSince(empty)
        val damaged = stored()
        assertNull(backUp())
        for ((id, content) in damaged) assertEquals(id, content, stored()[id])
        assertEquals(listOf("simplex2"), backedUpScopes())
    }

    /** Opens the restore screen of an account with no profile and looks in the folder. */
    private fun look(then: () -> Unit) {
        lose()
        openEngine()
        ActivityScenario.launch<SimplexLoginActivity>(SimplexLoginActivity.intent(context, slot)).use {
            onView(withId(R.id.sx_accept)).perform(scrollTo(), click())
            onView(withId(R.id.sx_restore_pass)).perform(scrollTo(), replaceText(PASS))
            onView(withId(R.id.sx_restore_find)).perform(scrollTo(), click())
            then()
        }
    }

    @Test
    fun aDamagedBackupDoesNotHideTheOthers() {
        profile()
        ready()
        assertNull(backUp())
        val first = docs.files.keys.toSet()
        another()
        assertNull(backUp())
        damageSince(first)
        look {
            eventually { onView(withId(R.id.sx_restore_damaged)).perform(scrollTo()).check(matches(isDisplayed())) }
            onView(withId(R.id.sx_restore_go)).perform(scrollTo()).check(matches(isDisplayed()))
        }
    }

    @Test
    fun withOnlyADamagedBackupTheFolderIsNotSaidToHoldNone() {
        profile()
        ready()
        val empty = docs.files.keys.toSet()
        assertNull(backUp())
        damageSince(empty)
        look {
            eventually { onView(withId(R.id.sx_restore_damaged)).perform(scrollTo()).check(matches(isDisplayed())) }
            onView(withId(R.id.sx_restore_empty)).check(doesNotExist())
            onView(withId(R.id.sx_restore_go)).check(doesNotExist())
        }
    }

    @Test
    fun aRunThatFailsAtAnyStepLeavesTheFolderTheWorkAndTheChatAsTheyWere() {
        profile()
        val session = ready()
        assertNull(backUp())
        val before = docs.files.values.map { it.toList() }.toSet()
        for (step in listOf("/_db export", "/_db import", "/_start main=off", "/_get items", "/_delete item")) {
            world.fail = step
            assertTrue(step, backUp() != null)
            assertEquals(step, before, docs.files.values.map { it.toList() }.toSet())
            assertFalse(step, work.exists())
            assertEquals(step, SxPhase.READY, session.state.phase)
            assertEquals(step, "/_start main=on", world.cores.first().commands.last { it.startsWith("/_st") })
            world.fail = null
        }
    }

    @Test
    fun aMessageThatWillNotGoStopsTheRun() {
        profile()
        ready()
        world.keepsDeleted = true
        assertTrue(backUp()!!.contains("disappearing"))
        assertTrue(SafFolder(docs).list().lines().size == 1)
        assertNothingStaged()
    }

    @Test
    fun severalProfilesNeedTheToggle() {
        profile(users = 2)
        ready()
        assertTrue(backUp()!!.contains("several profiles"))
        assertTrue(SafFolder(docs).list().lines().size == 1)
        BackupSettings(context).keepDisappearing = true
        assertNull(backUp())
    }

    @Test
    fun whatARunCutShortLeftIsGoneAtTheNextStart() {
        work.mkdirs()
        File(work, "live.zip").writeText("x")
        openEngine()
        session()
        assertFalse(work.exists())
    }

    @Test
    fun theOwnerRestoresOnTheScreenAndMustSayTheOldPhoneIsGone() {
        profile()
        ready()
        assertNull(backUp())
        lose()
        openEngine()
        ActivityScenario.launch<SimplexLoginActivity>(SimplexLoginActivity.intent(context, slot)).use {
            eventually { onView(withId(R.id.sx_restore_find)).perform(scrollTo()).check(matches(not(isEnabled()))) }
            onView(withId(R.id.sx_accept)).perform(scrollTo(), click())
            onView(withId(R.id.sx_restore_pass)).perform(scrollTo(), replaceText(PASS))
            onView(withId(R.id.sx_restore_find)).perform(scrollTo(), click())
            eventually { onView(withId(R.id.sx_restore_go)).perform(scrollTo(), click()) }
            eventually { onView(withText(R.string.sx_restore_lost)).perform(scrollTo()).check(matches(isDisplayed())) }
            onView(withId(R.id.sx_move_start)).perform(scrollTo()).check(matches(not(isEnabled())))
            assertTrue(sent("/_start main=on").isEmpty())
            onView(withId(R.id.sx_restore_lost)).perform(scrollTo(), click())
            onView(withId(R.id.sx_move_start)).perform(scrollTo(), click())
            eventually { assertEquals(1, sent("/_start main=on").size) }
        }
    }

    /** The restored screen of a profile whose account had Tor [on] when it was backed up. */
    private fun restoredWithTor(on: Boolean) {
        profile()
        if (on) File(dir, "tor").createNewFile()
        ready()
        assertNull(backUp())
        lose()
        openEngine()
        restore()
        val session = session()
        eventually { assertEquals(SxPhase.RESTORED, session.state.phase) }
    }

    private fun restoredScreen(check: () -> Unit) =
        ActivityScenario.launch<SimplexLoginActivity>(SimplexLoginActivity.intent(context, slot)).use {
            eventually { onView(withId(R.id.sx_restore_lost)).perform(scrollTo()).check(matches(isDisplayed())) }
            check()
        }

    private fun shown(id: Int) = onView(withText(id)).perform(scrollTo()).check(matches(isDisplayed()))

    private fun startIt() {
        onView(withId(R.id.sx_restore_lost)).perform(scrollTo(), click())
        onView(withId(R.id.sx_move_start)).perform(scrollTo(), click())
        eventually { assertEquals(1, sent("/_start main=on").size) }
    }

    /** What the started core was last told of its proxy, before it was started. */
    private fun startedThroughTor(): Boolean {
        val core = world.cores.last { "/_start main=on" in it.commands }
        val before = core.commands.take(core.commands.indexOf("/_start main=on"))
        return "\"socksProxy\":\":9050\"" in before.last { it.startsWith("/_network {") }
    }

    @Test
    fun aProfileThatUsedTorStartsThroughTor() {
        restoredWithTor(true)
        restoredScreen {
            onView(withId(R.id.sx_tor)).perform(scrollTo()).check(matches(isChecked()))
            shown(R.string.sx_restore_tor_on)
            startIt()
        }
        assertTrue(startedThroughTor())
    }

    @Test
    fun torIsChosenOnTheRestoredScreenBeforeAnythingStarts() {
        restoredWithTor(false)
        restoredScreen {
            onView(withId(R.id.sx_tor)).perform(scrollTo()).check(matches(not(isChecked())))
            shown(R.string.sx_restore_tor_off)
            onView(withId(R.id.sx_tor)).perform(scrollTo(), click())
            assertTrue(sent("/_start main=on").isEmpty())
            startIt()
        }
        assertTrue(startedThroughTor())
    }

    @Test
    fun aBackupThatDoesNotSayAboutTorIsSaidSo() {
        restoredWithTor(false)
        val marker = File(dir, SimplexMove.RESTORED)
        marker.writeText(JSONObject(marker.readText()).apply { remove("tor") }.toString())
        restoredScreen { shown(R.string.sx_restore_tor_unknown) }
    }

    @Test
    fun aRefusedProfileDoesNotCountAsAFailedBackupOfTheRest() {
        profile(users = 2)
        ready()
        val before = System.currentTimeMillis()
        assertTrue(backUp()!!.contains("several profiles"))
        val settings = BackupSettings(context)
        assertTrue("the other networks were saved", settings.lastOkMS >= before)
        assertTrue(settings.lastFailure.contains("several profiles"))
    }

    @Test
    fun aSimplexFailureThatIsNoRefusalStillCounts() {
        profile()
        ready()
        world.fail = "/_db export"
        assertTrue(backUp() != null)
        assertEquals(0L, BackupSettings(context).lastOkMS)
    }

    @Test
    fun aReplyWhoseQuotedMessageIsGoneIsLeftOut() {
        profile()
        // As the core words a quote of a message it no longer has: the text, and no number.
        val reply = message(10, "answers what is gone").put("quotedItem", JSONObject().put("content", JSONObject().put("type", "text").put("text", "EXPIRED")))
        val database = File(dir, Simplex.DATABASE + "_chat.db")
        val state = JSONObject(database.readText())
        state.getJSONArray("items").put(reply)
        database.writeText(state.toString())
        ready()
        assertNull(backUp())
        lose()
        openEngine()
        restore()
        for (word in listOf("EXPIRED", "answers what is gone")) assertFalse("restored: $word", word in restoredDatabase())
    }

    @Test
    fun aFolderThatStillHoldsDisappearingMessagesIsSaidSo() {
        profile()
        val settings = BackupSettings(context)
        settings.keepDisappearing = true
        ready()
        assertNull(backUp())
        assertEquals("", settings.timedHeld)
        val before = docs.files.values.map { it.toList() }.toSet()
        val database = File(dir, Simplex.DATABASE + "_chat.db")
        database.writeText(JSONObject(database.readText()).put("users", 2).toString())
        settings.keepDisappearing = false
        assertTrue(backUp()!!.contains("several profiles"))
        assertTrue(settings.timedHeld.isNotEmpty())
        assertEquals("the only backup stays", before, docs.files.values.map { it.toList() }.toSet())
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context)).use {
            onView(withId(R.id.backup_timed_warning)).perform(scrollTo()).check(matches(isDisplayed()))
        }
        database.writeText(JSONObject(database.readText()).put("users", 1).toString())
        assertNull(backUp())
        assertEquals("", settings.timedHeld)
    }

    @Test
    fun removingTheAccountDuringARunLeavesTheBackupAndNoKey() {
        profile()
        BackupSettings(context).keepDisappearing = true
        ready()
        assertNull(backUp())
        val before = docs.files.values.map { it.toList() }.toSet()
        // After the export is written, as the chat is started again.
        val inExport = CountDownLatch(1)
        val release = CountDownLatch(1)
        world.beforeStart = {
            world.beforeStart = null
            inExport.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        val run = Thread { Backup.runNow(context) }.apply { start() }
        assertTrue(inExport.await(20, TimeUnit.SECONDS))
        val removal = Thread { Engine.removeSimplex(context, slot) }.apply { start() }
        removal.join(8_000)
        release.countDown()
        run.join(30_000)
        removal.join(30_000)
        assertFalse(run.isAlive || removal.isAlive)
        assertEquals(before, docs.files.values.map { it.toList() }.toSet())
        assertFalse("a key was made anew", File(context.filesDir, "$slot.key").exists())
        assertFalse(work.exists())
    }

    @Test
    fun aRunDoesNotWaitForEverForTheExport() {
        profile()
        BackupSettings(context).keepDisappearing = true
        val session = ready()
        val release = CountDownLatch(1)
        world.beforeExport = { release.await(60, TimeUnit.SECONDS) }
        SimplexSession.exportWaitMS = 500
        var said: String? = null
        val run = Thread { said = Backup.runNow(context) }.apply { start() }
        run.join(15_000)
        val ended = !run.isAlive
        release.countDown()
        run.join(30_000)
        assertTrue("still waiting", ended)
        assertTrue(said != null)
        session.idle()
        assertEquals(SxPhase.READY, session.state.phase)
    }

    @Test
    fun aChatThatDidNotStartAgainAfterARunIsTriedAnew() {
        profile()
        BackupSettings(context).keepDisappearing = true
        val session = ready()
        SimplexSession.retryDelaysMS = List(40) { 250L }
        world.beforeExport = { world.fail = "/_start main=on" }
        backUp()
        eventually { assertEquals(SxPhase.STOPPED, session.state.phase) }
        world.fail = null
        eventually { assertEquals(SxPhase.READY, session.state.phase) }
    }

    @Test
    fun theProfilesNumberIsNeverHalfWritten() {
        dir.mkdirs()
        SimplexBackup.identify(dir, "first", slot)
        File(dir, "backup-id").inputStream().use { old ->
            SimplexBackup.identify(dir, "second", slot)
            assertEquals("the file was written in place", "first", old.readBytes().decodeToString())
        }
        assertEquals("second", SimplexBackup.id(dir))
    }

    @Test
    fun oneBackupIsNotRestoredIntoTwoAccountsAtOnce() {
        profile()
        ready()
        assertNull(backUp())
        lose()
        val first = SimplexMove(context, slot)
        first.restore(SafFolder(docs), PASS, slot)
        // Arrived and not yet in its account.
        val error = runCatching { SimplexMove(context, "simplex2").restore(SafFolder(docs), PASS, slot) }.exceptionOrNull()
        assertEquals(SxMoveFault.HERE, (error as SxMoveError?)?.fault)
        first.discard()
    }

    @Test
    fun theBackupScreenSaysThatTheFolderCanTakeOverTheIdentity() {
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context)).use {
            onView(withId(R.id.backup_simplex_warning)).perform(scrollTo()).check(matches(isDisplayed()))
        }
    }

    private companion object {
        const val PASS = "four random enough words"
    }
}

/** Databases of fake cores, each a file that holds what is in it and opens with one key. */
class SxWorld {
    val cores = CopyOnWriteArrayList<FakeSx>()

    /** A command that starts with this is refused, by every core. */
    @Volatile var fail: String? = null

    /** Runs before an export answers. */
    @Volatile var beforeExport: (() -> Unit)? = null

    /** Runs before a start is answered. */
    @Volatile var beforeStart: (() -> Unit)? = null

    /** The core says it deleted and did not. */
    @Volatile var keepsDeleted = false

    fun write(database: File, key: String, state: JSONObject) {
        database.parentFile!!.mkdirs()
        database.writeText(JSONObject(state.toString()).put("key", key).toString())
    }

    fun open(path: String, key: String): SxTransport {
        val database = File(path + "_chat.db")
        if (database.exists() && JSONObject(database.readText()).getString("key") != key) throw SxOpenError("errorNotADatabase")
        if (!database.exists()) write(database, key, state(0))
        val core = FakeSx()
        var started = false
        var filesFolder = ""
        fun read() = JSONObject(database.readText())
        fun items() = read().getJSONArray("items").let { list -> (0 until list.length()).map(list::getJSONObject) }
        fun ok() = JSONObject().put("type", "cmdOk")
        fun needsStart() {
            if (!started) throw SxError("chatNotStarted")
        }
        fun on(prefix: String, answer: (String) -> JSONObject) = core.on(prefix) { command ->
            if (fail?.let(command::startsWith) == true) throw SxError("exception")
            answer(command)
        }
        // Every step can be made to fail; the ones below are asked first.
        core.on("/") { command ->
            if (fail?.let(command::startsWith) == true) throw SxError("exception")
            when {
                command == "/u" -> if (read().getInt("users") > 0) SxFixtures.result("activeUser") else throw SxError("noActiveUser")
                command == "/network" -> SxFixtures.result("networkConfig")
                command.startsWith("/_operators") -> SxFixtures.result("serverOperatorConditions")
                else -> ok()
            }
        }
        on("/set file paths") {
            filesFolder = JSONObject(it.removePrefix("/set file paths ")).getString("appFilesFolder")
            ok()
        }
        on("/_start") {
            beforeStart?.invoke()
            started = true
            SxFixtures.result("chatStarted")
        }
        on("/_stop") {
            started = false
            JSONObject().put("type", "chatStopped")
        }
        on("/users") {
            JSONObject().put("type", "usersList").put("users", JSONArray(List(read().getInt("users")) { JSONObject().put("user", JSONObject().put("userId", it + 1)) }))
        }
        on("/_get chats") { SxFixtures.chats(SxFixtures.direct(2, "Bea") to items().lastOrNull()) }
        on("/_get chat @") { command ->
            needsStart()
            val before = Regex("before=(\\d+)").find(command)?.groupValues?.get(1)?.toLong() ?: Long.MAX_VALUE
            val page = items().filter { it.getJSONObject("meta").getLong("itemId") < before }.takeLast(50)
            SxFixtures.page(SxFixtures.direct(2, "Bea"), *page.toTypedArray())
        }
        // As the real one reads them: of every chat, ordered by time and then number, a page ending before an item.
        // Two at a time, so that a caller that does not page misses some.
        on("/_get items") { command ->
            needsStart()
            val order = compareBy<JSONObject>({ it.getJSONObject("meta").getString("itemTs") }, { it.getJSONObject("meta").getLong("itemId") })
            val all = items().sortedWith(order)
            val before = Regex("before=(\\d+)").find(command)?.groupValues?.get(1)?.toLong()
            val older = if (before == null) all else all.take(all.indexOfFirst { it.getJSONObject("meta").getLong("itemId") == before })
            val page = older.takeLast(2).map {
                JSONObject().put("chatInfo", it.optJSONObject("chat") ?: SxFixtures.direct(2, "Bea")).put("chatItem", it)
            }
            JSONObject().put("type", "chatItems").put("chatItems", JSONArray(page))
        }
        on("/_delete item") { command ->
            needsStart()
            val (chat, id, mode) = command.removePrefix("/_delete item ").split(" ")
            check((chat == "@2" || chat == "*1") && mode == "internal")
            if (!keepsDeleted) {
                val state = read()
                state.put("items", JSONArray(items().filter { it.getJSONObject("meta").getLong("itemId") != id.toLong() }))
                database.writeText(state.toString())
            }
            JSONObject().put("type", "chatItemsDeleted").put("chatItemDeletions", JSONArray())
        }
        on("/_db export") { command ->
            check(!started) { "exported while running" }
            val asked = JSONObject(command.removePrefix("/_db export "))
            beforeExport?.invoke()
            // Not with the account's own files: they go to the backup one by one.
            check(File(filesFolder).list().isNullOrEmpty())
            ZipOutputStream(File(asked.getString("archivePath")).outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("simplex_v1_chat.db"))
                zip.write(database.readBytes())
                zip.putNextEntry(ZipEntry("simplex_v1_agent.db"))
                zip.write("agent".toByteArray())
            }
            SxFixtures.result("archiveExported")
        }
        on("/_db import") { command ->
            val asked = JSONObject(command.removePrefix("/_db import "))
            ZipInputStream(File(asked.getString("archivePath")).inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == "simplex_v1_chat.db") database.writeBytes(zip.readBytes())
                }
            }
            SxFixtures.result("archiveImported")
        }
        on("/_db encryption") { command ->
            val asked = JSONObject(command.removePrefix("/_db encryption "))
            val state = read()
            check(state.getString("key") == asked.getString("currentKey"))
            database.writeText(state.put("key", asked.getString("newKey")).toString())
            ok()
        }
        cores += core
        return core
    }

    companion object {
        fun state(users: Int, vararg items: JSONObject): JSONObject =
            JSONObject().put("users", users).put("items", JSONArray(items.toList()))
    }
}
