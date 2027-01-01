package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class BackupScreenTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()
    private val settings get() = BackupSettings(context)
    private val folder = "content://com.example.tree/tree/Backup%3Afolder"

    @Before
    fun setUp() {
        BackupWork.reset()
        useFake(fake)
        settings.clear()
        Backup.keyStore(context).delete()
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
    }

    @After
    fun tearDown() {
        Backup.folderFactory = Backup.defaultFolderFactory
        fake.restoreGate?.countDown()
        BackupWork.reset()
        settings.clear()
        Backup.keyStore(context).delete()
        Backup.unschedule(context)
        Engine.reset()
    }

    @Test
    fun theScreenSaysTelegramIsNotInTheBackup() {
        open().use {
            eventually { onView(withText(org.hamcrest.Matchers.containsString("Telegram: its chats stay on Telegram's servers"))).check(matches(isDisplayed())) }
        }
    }

    private fun open() = ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context, folder))

    private fun type(id: Int, text: String) =
        onView(withId(id)).perform(replaceText(text), closeSoftKeyboard())

    private fun setUpWith(first: String, second: String) {
        type(R.id.backup_pass, first)
        type(R.id.backup_pass2, second)
        onView(withId(R.id.backup_setup)).perform(click())
    }

    @Test
    fun aWeakOrMismatchedPassphraseIsRefusedAndNothingIsSet() {
        open().use {
            setUpWith("", "")
            shows("Enter the passphrase of the backup.")
            assertEquals(emptyList<String>(), fake.backupCalls)
            // The engine decides: a folder that is already a backup opens with the passphrase it has.
            fake.backupFailure = BackupWeakPassphrase
            setUpWith("short", "short")
            shows("That passphrase is easy to guess. Use at least 12 characters, for example four random words.")
            assertFalse(settings.configured)
            fake.backupFailure = null
            fake.backupCalls.clear()
            setUpWith("long enough passphrase", "another passphrase")
            shows("The two passphrases differ.")
            assertEquals(emptyList<String>(), fake.backupCalls)
            assertFalse(settings.configured)
        }
    }

    @Test
    fun theOwnerChoosesWhetherMessagesThatDisappearAreKept() {
        settings.configure(folder, 1)
        open().use {
            onView(withId(R.id.backup_disappearing)).perform(androidx.test.espresso.action.ViewActions.scrollTo())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.isNotChecked()))
                .perform(androidx.test.espresso.action.ViewActions.click())
            eventually { assertTrue(settings.keepDisappearing) }
        }
    }

    @Test
    fun settingUpKeepsTheKeyProtectedBacksUpAndShowsWhen() {
        open().use {
            setUpWith("a long passphrase", "a long passphrase")
            eventually { assertTrue(settings.configured) }
            eventually { assertEquals(listOf("setup:17", "run:messenger"), fake.backupCalls) }
            eventually { assertTrue(settings.lastOkMS > 0) }
            assertEquals(folder, settings.folder)
            assertEquals(fake.backupKeyBytes.toList(), Backup.keyStore(context).load()!!.toList())
            eventually { onView(withId(R.id.backup_status)).check(matches(withText(org.hamcrest.Matchers.startsWith("Last backup finished")))) }
            onView(withId(R.id.backup_now)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            // the passphrase is not kept on screen
            onView(withId(R.id.backup_pass)).check(matches(withText("")))
        }
    }

    @Test
    fun theDailyJobWaitsForTheFirstBackup() {
        // The system may start the job as soon as it has it, and of two runs at once one is refused with a failure.
        Backup.place = { _, _ -> fake.backupCalls.add("job") }
        open().use {
            setUpWith("a long passphrase", "a long passphrase")
            eventually { assertEquals(4, fake.backupCalls.size) }
            assertEquals(listOf("setup:17", "run:messenger", "job", "job"), fake.backupCalls)
        }
    }

    @Test
    fun aWrongPassphraseIsExplainedAndSetsNothing() {
        fake.backupFailure = BackupWrongPassphrase
        open().use {
            setUpWith("a long passphrase", "a long passphrase")
            shows("That passphrase does not open this folder.")
            assertFalse(settings.configured)
            assertEquals(null, Backup.keyStore(context).load())
        }
    }

    @Test
    fun aRestoreThatStoppedSaysHowFarItGot() {
        fake.backupFailure = "restored 3 of 5 months (1 chats, 40 messages, 2 files); run it again to finish: sqlite3: constraint failed"
        open().use {
            type(R.id.backup_pass, "a long passphrase")
            onView(withId(R.id.backup_restore)).perform(click())
            shows("restored 3 of 5 months (1 chats, 40 messages, 2 files). Run the restore again to finish.")
        }
    }

    @Test
    fun anOwedAccountIsRestoredOnlyAfterTheOwnerSaysSo() {
        settings.configure(folder, 1)
        Backup.keyStore(context).save(ByteArray(32) { 5 })
        settings.owe(setOf("messenger"))
        open().use {
            eventually { onView(withText("Restore earlier chats of Messenger")).perform(click()) }
            assertEquals(emptyList<String>(), fake.backupCalls)
            onView(withText("Restore")).perform(click())
            shows("Restored 1 chats and 2 messages.")
            assertEquals(listOf("restoreKey:messenger:true"), fake.backupCalls)
            assertTrue(settings.owed.isEmpty())
        }
    }

    @Test
    fun anAccountTheOwnerDoesNotRestoreIsBackedUpFromThenOn() {
        settings.configure(folder, 1)
        Backup.keyStore(context).save(ByteArray(32) { 5 })
        settings.owe(setOf("messenger"))
        open().use {
            eventually { onView(withText("Don't restore into Messenger")).perform(click()) }
            onView(withText("Don't restore")).perform(click())
            eventually { assertTrue(settings.owed.isEmpty()) }
            assertEquals(emptyList<String>(), fake.backupCalls)
            onView(withId(R.id.backup_now)).perform(click())
            eventually { assertEquals(listOf("run:messenger"), fake.backupCalls) }
        }
    }

    @Test
    fun restoreOnAWipedPhoneNeedsNoConfirmation() {
        open().use {
            type(R.id.backup_pass, "a long passphrase")
            onView(withId(R.id.backup_restore)).perform(click())
            shows("Restored 1 chats and 2 messages.")
            assertEquals(listOf("restore:messenger:false", "setup:17"), fake.backupCalls)
            // The accounts that have no engine here yet are owed their scopes, restored when they are added.
            val later = (2..5).map { "messenger$it" } + (1..5).map { "whatsapp$it" } + "instagram" + (2..5).map { "instagram$it" } + "signal"
            assertEquals(later.toSet(), settings.owed)
            assertTrue(settings.configured)
            assertNotNull(Backup.keyStore(context).load())
        }
    }

    @Test
    fun restoreOverChatsAsksFirstAndChangesNothingUntilTold() {
        fake.chatsPresent = true
        open().use {
            type(R.id.backup_pass, "a long passphrase")
            onView(withId(R.id.backup_restore)).perform(click())
            shows("Merge the backup into this phone's chats?")
            assertEquals(listOf("restore:messenger:false"), fake.backupCalls)
            assertFalse(settings.configured)
            onView(withText("Cancel")).perform(click())
            assertEquals(listOf("restore:messenger:false"), fake.backupCalls)
            onView(withId(R.id.backup_restore)).perform(click())
            onView(withText("Merge")).perform(click())
            shows("Restored 1 chats and 2 messages.")
            assertEquals(listOf("restore:messenger:false", "restore:messenger:false", "restore:messenger:true", "setup:17"), fake.backupCalls)
        }
    }

    @Test
    fun aDamagedBackupIsReportedAndTheRestRestored() {
        fake.restoreResult = """{"chats":2,"messages":9,"files":1,"missing":["a"],"damaged":["b","c"],"extra":{}}"""
        open().use {
            type(R.id.backup_pass, "a long passphrase")
            onView(withId(R.id.backup_restore)).perform(click())
            shows("Restored 2 chats and 9 messages. 3 pieces were missing or damaged; the rest was restored.")
        }
    }

    @Test
    fun stoppingForgetsTheKeyAfterAsking() {
        settings.configure(folder, 5)
        Backup.keyStore(context).save(ByteArray(32) { 1 })
        open().use {
            onView(withId(R.id.backup_stop)).perform(click())
            onView(withText("Cancel")).perform(click())
            assertTrue(settings.configured)
            onView(withId(R.id.backup_stop)).perform(click())
            onView(withText("Stop")).perform(click())
            eventually { assertFalse(settings.configured) }
            assertEquals(null, Backup.keyStore(context).load())
            onView(withId(R.id.backup_setup)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
        }
    }

    @Test
    fun theLastFailureIsShownWithoutText() {
        settings.configure(folder, 5)
        settings.failed("IOException")
        open().use {
            shows("No backup has finished. Last problem: IOException.")
        }
    }

    // A restore is the engine's, not the screen's: turning or leaving the screen does not lose it

    private fun restoreHeld(): ActivityScenario<BackupActivity> {
        fake.restoreGate = java.util.concurrent.CountDownLatch(1)
        val scenario = open()
        type(R.id.backup_pass, "a long passphrase")
        onView(withId(R.id.backup_restore)).perform(click())
        eventually { assertEquals(listOf("restore:messenger:false"), fake.backupCalls) }
        return scenario
    }

    @Test
    fun aTurnedScreenStaysBusyAndThenAsksToMergeOnTheNewScreen() {
        fake.chatsPresent = true
        restoreHeld().use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                assertFalse("restore", activity.findViewById<android.widget.Button>(R.id.backup_restore).isEnabled)
                assertFalse("setup", activity.findViewById<android.widget.Button>(R.id.backup_setup).isEnabled)
            }
            shows("Restoring...")
            fake.restoreGate!!.countDown()
            shows("Merge the backup into this phone's chats?")
            onView(withText("Cancel")).perform(click())
            eventually {
                scenario.onActivity { assertTrue(it.findViewById<android.widget.Button>(R.id.backup_restore).isEnabled) }
            }
        }
    }

    @Test
    fun aScreenThatIsGoneBeforeTheEngineAsksToMergeLeavesAWordForTheNextOne() {
        fake.chatsPresent = true
        val scenario = restoreHeld()
        scenario.close()
        fake.restoreGate!!.countDown()
        eventually { assertFalse(BackupWork.busy) }
        assertEquals(listOf("restore:messenger:false"), fake.backupCalls)
        open().use {
            shows("This phone already has chats. Open Backup and restore again to merge the backup in.")
            eventually {
                it.onActivity { activity -> assertTrue(activity.findViewById<android.widget.Button>(R.id.backup_restore).isEnabled) }
            }
        }
    }

    @Test
    fun aScreenThatIsGoneBeforeARestoreEndsStillKeepsWhatTheRestoreDid() {
        val scenario = restoreHeld()
        scenario.close()
        fake.restoreGate!!.countDown()
        eventually { assertTrue(settings.configured) }
        assertNotNull(Backup.keyStore(context).load())
        eventually { assertFalse(BackupWork.busy) }
        open().use { shows("Restored 1 chats and 2 messages.") }
    }
}
