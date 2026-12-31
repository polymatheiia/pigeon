package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The app lock: what it covers, what opens it, and what does not happen behind it. The system's prompt is played here. */
class AppLockTest {
    @get:Rule val permission = notifications()

    private val settings get() = AppSettings(context)
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }
    private val source = FakeSource().apply { addChat("f1", "Carol Example") }
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** The prompts that were shown, each with what answers it. */
    private val prompts = mutableListOf<(Boolean) -> Unit>()

    @Before
    fun start() {
        AppLock.reset()
        manager.cancelAll()
        AppLock.deviceSecure = { true }
        AppLock.prompt = { _, answer -> prompts += answer }
        useFake(fake, source)
    }

    @After
    fun stop() {
        settings.clear()
        Engine.reset()
        manager.cancelAll()
        AppLock.reset()
    }

    private fun lockOn() { settings.appLock = true }

    private fun ActivityScenario<*>.covered(): Boolean {
        var covered = false
        onActivity {
            val cover = it.window.decorView.findViewById<View>(R.id.lock_cover)
            val hidden = it.findViewById<View>(android.R.id.content).visibility != View.VISIBLE
            assertEquals("the cover and the hidden screen go together", cover != null, hidden)
            covered = cover != null
        }
        return covered
    }

    private fun ActivityScenario<*>.answer(yes: Boolean) = onActivity { prompts.removeAt(prompts.size - 1)(yes) }

    private fun secure(activity: Activity) = activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun withoutTheLockNothingIsAskedOrCovered() {
        // The seal is its own switch, on unless turned off.
        settings.hideScreens = false
        launch<ChatListActivity>().use {
            assertFalse(it.covered())
            it.onActivity { screen -> assertFalse(secure(screen)) }
        }
        assertEquals(0, prompts.size)
    }

    @Test
    fun everyScreenIsCoveredUntilTheOwnerIsKnown() {
        lockOn()
        val screens = listOf(
            Intent(context, ChatListActivity::class.java), Intent(context, SettingsActivity::class.java),
            Intent(context, AccountsActivity::class.java),
            Intent(context, FolderEditorActivity::class.java), ThreadActivity.intent(context, ChatKey("fake", "f1"), "Carol Example"),
            LoginActivity.intent(context, "messenger"), WhatsAppLoginActivity.intent(context, "whatsapp1"),
            Intent(context, TelegramLoginActivity::class.java), Intent(context, LogActivity::class.java),
            MatrixLoginActivity.intent(context, "matrix"), MatrixVerifyActivity.intent(context, "matrix"),
            SimplexLoginActivity.intent(context, "simplex"), SignalLoginActivity.intent(context),
            Intent(context, SuggestionsActivity::class.java), LinkActivity.intent(context, ChatKey("fake", "f1"), "Carol Example"),
            Intent(context, BackupActivity::class.java), Intent(context, ScheduledActivity::class.java),
            Intent(context, NewChatActivity::class.java),
            Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hello"),
        )
        // A new screen has to be put in this list. The redirect and the sms: link screen show nothing: each hands the
        // address on to a screen of the list and is gone. The second is only in a build that can be the SMS app.
        val declared = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_ACTIVITIES)
            .activities!!.map { it.name }.filter { it.startsWith("dev.polymatheiia.pigeon.") }.toSet()
        assertEquals(declared, screens.map { it.component!!.className }.toSet() + RingActivity::class.java.name +
            MatrixRedirectActivity::class.java.name +
            listOfNotNull(SmsComposeActivity::class.java.name.takeIf { SmsRole.offered(context) }))
        for (intent in screens) {
            AppLock.lock()
            ActivityScenario.launch<Activity>(intent).use {
                val name = intent.component!!.shortClassName
                if (it.state == Lifecycle.State.DESTROYED) return@use
                assertTrue(name, it.covered())
                it.onActivity { screen -> assertTrue(name, secure(screen)) }
            }
        }
    }

    @Test
    fun theOwnerOpensItAndLeavingLocksIt() {
        lockOn()
        launch<ChatListActivity>().use {
            assertEquals("asked at once, and once", 1, prompts.size)
            it.answer(false)
            assertTrue(it.covered())
            assertEquals("a refusal does not ask again by itself", 0, prompts.size)
            it.onActivity { screen -> screen.window.decorView.findViewById<Button>(R.id.lock_open).performClick() }
            it.answer(true)
            assertFalse(it.covered())
            shows("Carol Example")
            // Turned over, it stays open.
            it.recreate()
            assertFalse(it.covered())
            it.moveToState(Lifecycle.State.CREATED)
            it.moveToState(Lifecycle.State.RESUMED)
            assertTrue(it.covered())
            assertEquals(1, prompts.size)
        }
    }

    @Test
    fun aChatBehindTheLockIsNotRead() {
        source.deliver("f1", "m1", "secret", 1000, notify = false)
        lockOn()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("fake", "f1"), "Carol Example")).use {
            engineIdle()
            android.os.SystemClock.sleep(500)
            engineIdle()
            assertEquals(emptyList<Any>(), source.markedRead.toList())
            assertNull("its messages still notify", Engine.onScreen)
            it.answer(true)
            eventually { assertEquals(1, source.markedRead.size) }
            assertEquals(ChatKey("fake", "f1"), Engine.onScreen)
        }
    }

    @Test
    fun anOpenDialogIsNotLeftOverTheCover() {
        lockOn()
        launch<ChatListActivity>().use {
            it.answer(true)
            lateinit var dialog: AlertDialog
            it.onActivity { screen -> dialog = screen.look.show(AlertDialog.Builder(screen).setMessage("private words").create()) }
            it.onActivity { assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) }
            it.moveToState(Lifecycle.State.CREATED)
            it.moveToState(Lifecycle.State.RESUMED)
            it.onActivity { assertEquals(View.GONE, dialog.window!!.decorView.visibility) }
            it.onActivity { screen ->
                val late = screen.look.show(AlertDialog.Builder(screen).setMessage("a late one").create())
                assertEquals(View.GONE, late.window!!.decorView.visibility)
            }
            it.answer(true)
            it.onActivity { assertEquals(View.VISIBLE, dialog.window!!.decorView.visibility) }
        }
    }

    @Test
    fun aPhoneThatLostItsScreenLockStaysCovered() {
        lockOn()
        AppLock.deviceSecure = { false }
        launch<ChatListActivity>().use {
            assertTrue(it.covered())
            assertEquals(0, prompts.size)
            it.onActivity { screen ->
                assertEquals(context.getString(R.string.lock_needs_screen_lock), screen.window.decorView.findViewById<TextView>(R.id.lock_note).text)
            }
        }
    }

    // Settings

    private fun LinearLayout.toggle(id: Int): Switch = findViewById(id)

    @Test
    fun turningItOnOrOffTakesTheOwner() {
        settings.hideScreens = false
        launch<SettingsActivity>().use { scenario ->
            lateinit var column: LinearLayout
            scenario.onActivity {
                column = LinearLayout(it).apply { orientation = LinearLayout.VERTICAL }
                PrivacySection(SettingsKit(it), settings).build(column)
                assertTrue("the text in notifications does not hang on the lock", column.toggle(R.id.settings_lock_notify).isEnabled)
                column.toggle(R.id.settings_app_lock).isChecked = true
                assertFalse("not before the owner is known", settings.appLock)
            }
            scenario.answer(false)
            scenario.onActivity {
                assertFalse(column.toggle(R.id.settings_app_lock).isChecked)
                assertFalse(settings.appLock)
                column.toggle(R.id.settings_app_lock).isChecked = true
            }
            scenario.answer(true)
            scenario.onActivity {
                assertTrue(settings.appLock)
                assertTrue(column.toggle(R.id.settings_app_lock).isChecked)
                assertTrue(column.toggle(R.id.settings_lock_notify).isEnabled)
                assertTrue("in force at once", secure(it))
            }
            assertFalse(scenario.covered())
            scenario.onActivity { column.toggle(R.id.settings_app_lock).isChecked = false; assertTrue(settings.appLock) }
            scenario.answer(true)
            scenario.onActivity { assertFalse(settings.appLock); assertFalse(secure(it)) }
        }
    }

    @Test
    fun aPhoneWithoutAScreenLockCannotTurnItOn() {
        AppLock.deviceSecure = { false }
        launch<SettingsActivity>().use { scenario ->
            scenario.onActivity {
                val column = LinearLayout(it).apply { orientation = LinearLayout.VERTICAL }
                PrivacySection(SettingsKit(it), settings).build(column)
                column.toggle(R.id.settings_app_lock).isChecked = true
                assertFalse(column.toggle(R.id.settings_app_lock).isChecked)
                assertEquals(context.getString(R.string.lock_needs_screen_lock), column.findViewById<TextView>(R.id.settings_app_lock_note).text)
            }
        }
        assertFalse(settings.appLock)
        assertEquals(0, prompts.size)
    }

    @Test
    fun screensCanBeHiddenWithoutTheLock() {
        settings.hideScreens = true
        launch<ChatListActivity>().use {
            it.onActivity { screen -> assertTrue(secure(screen)) }
            assertFalse(it.covered())
        }
    }

    @Test
    fun aBackupNeitherTakesNorChangesTheLock() {
        lockOn()
        settings.hideScreens = true
        settings.lockedNotificationText = true
        assertEquals(emptyMap<String, String>(), settings.export())
        settings.clear()
        settings.import(mapOf(AppSettings.BACKUP_KEY to """{"appLock":true,"hideScreens":false,"lockedNotificationText":true}"""))
        assertFalse(settings.appLock || settings.lockedNotificationText)
        assertTrue(settings.hideScreens)
    }

    // Notifications

    private fun arrive(id: String, text: String) = source.deliver("f1", id, text, System.currentTimeMillis())

    private fun posted(): Notification = eventually { manager.activeNotifications.single { it.id == Notifier.CHAT_NOTIFICATION }.notification }

    private fun everythingIn(notification: Notification) = notification.extras.keySet().joinToString { key ->
        @Suppress("DEPRECATION") val value = notification.extras.get(key)
        key + "=" + if (value is Array<*>) value.joinToString() else value.toString()
    }

    @Test
    fun aNotificationSaysNothingWhileTheLockIsOn() {
        lockOn()
        openEngine()
        arrive("m1", "secret words")
        val quiet = posted()
        assertFalse(everythingIn(quiet), everythingIn(quiet).contains("secret") || everythingIn(quiet).contains("Carol"))
        assertEquals("nothing can be sent from it", 0, quiet.actions?.size ?: 0)
        assertNotNull("a tap opens the chat, behind the lock", quiet.contentIntent)
        assertEquals(context.getString(R.string.notify_new_message), Notification.MessagingStyle.Message.getMessagesFromBundleArray(quiet.extras.getParcelableArray(Notification.EXTRA_MESSAGES)).last().text)
    }

    @Test
    fun theOwnerMayKeepTheTextInNotifications() {
        lockOn()
        settings.lockedNotificationText = true
        openEngine()
        arrive("m1", "secret words")
        assertTrue(everythingIn(posted()).contains("Carol"))
        assertEquals(1, posted().actions.size)
    }

    @Test
    fun whatIsShownAlreadyGoesQuietWhenTheLockIsTurnedOnAndTheTextOff() {
        settings.lockedNotificationText = true
        openEngine()
        arrive("m1", "secret words")
        assertTrue(everythingIn(posted()).contains("Carol"))
        lockOn()
        settings.lockedNotificationText = false
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.quieten() }
        eventually { assertFalse(everythingIn(posted()).contains("Carol")) }
        assertEquals(0, posted().actions?.size ?: 0)
    }

    @Test
    fun remindersAndScheduledMessagesNameNobody() {
        lockOn()
        val due = OrganiseNotifier(context)
        due.reminder(ChatKey("fake", "f1"), "Carol Example")
        due.waiting(ScheduledMessage(ChatKey("fake", "f1"), "s1", "secret", 1000, ScheduleState.LATE, "too late"), "Carol Example", "Fake")
        val shown = eventually { manager.activeNotifications.filter { it.id in OrganiseNotifier.IDS }.also { assertEquals(2, it.size) } }
        for (one in shown) {
            assertFalse(everythingIn(one.notification), everythingIn(one.notification).contains("Carol"))
            assertEquals(0, one.notification.actions?.size ?: 0)
        }
    }

    @Test
    fun aCallRingsWithoutANameAndCanStillBeDeclined() {
        lockOn()
        ActivityScenario.launch<RingActivity>(RingActivity.intent(context, "fake", "call1", "Carol Example", false)).use {
            it.onActivity { screen ->
                assertNull(screen.window.decorView.findViewById<View>(R.id.lock_cover))
                assertFalse(screen.findViewById<TextView>(R.id.ring_name).text.contains("Carol"))
                assertTrue(screen.findViewById<Button>(R.id.ring_decline).isEnabled)
            }
        }
        assertEquals(0, prompts.size)
    }
}
