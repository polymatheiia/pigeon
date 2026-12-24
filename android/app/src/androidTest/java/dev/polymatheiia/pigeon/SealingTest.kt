package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.app.assist.AssistContent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ActivityScenario.launch
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** UiAutomation.FLAG_NOT_ACCESSIBILITY_TOOL, which is for tests and not in the SDK: the automation then counts as an agent. */
private const val NOT_A_TOOL = 4

/** Every window is sealed against assistants unless the owner turns that off, and notifications say little. */
class SealingTest {
    @get:Rule val permission = notifications()

    private val settings get() = AppSettings(context)
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }
    private val source = FakeSource().apply { addChat("f1", "Carol Example") }
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun start() {
        manager.cancelAll()
        useFake(fake, source)
    }

    @After
    fun stop() {
        settings.clear()
        Engine.reset()
        manager.cancelAll()
    }

    private fun flagged(view: View) = (view.layoutParams as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun views(root: View): List<View> =
        listOf(root) + ((root as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())

    private fun assertSealed(on: Boolean, root: View) {
        assertEquals("FLAG_SECURE", on, flagged(root))
        assertEquals("content capture", on, root.importantForContentCapture == View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS)
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            for (view in views(root)) assertEquals("$view", on, view.isAccessibilityDataSensitive)
        }
    }

    private fun ActivityScenario<*>.sealed(on: Boolean) = onActivity { assertSealed(on, (it as Activity).window.decorView) }

    private fun ActivityScenario<*>.flip() = onActivity {
        settings.hideScreens = !settings.hideScreens
        AppLock.changed()
    }

    // Windows

    @Test
    fun aFreshInstallIsSealed() {
        assertTrue(settings.hideScreens)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            it.sealed(true)
        }
    }

    @Test
    fun theSwitchReachesAnOpenScreenAtOnceBothWays() {
        launch<ChatListActivity>().use {
            shows("Bob Example")
            // Read once, so that what each view remembers has to be taken back.
            it.sealed(true)
            it.flip()
            it.sealed(false)
            it.flip()
            it.sealed(true)
        }
    }

    @Test
    fun aDialogIsSealedAndFollowsTheSwitch() {
        launch<SettingsActivity>().use { scenario ->
            lateinit var dialog: android.app.AlertDialog
            scenario.onActivity { dialog = android.app.AlertDialog.Builder(it).setMessage("Anything").setPositiveButton("OK", null).showThemed() }
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertSealed(true, dialog.window!!.decorView) }
            scenario.flip()
            scenario.onActivity { assertSealed(false, dialog.window!!.decorView) }
            scenario.flip()
            scenario.onActivity { assertSealed(true, dialog.window!!.decorView) }
        }
    }

    @Test
    fun theDateAndTimePickersAreSealed() {
        launch<SettingsActivity>().use { scenario ->
            scenario.onActivity { TimePick.pick(it, "When") {} }
            fun picker(type: Class<out View>) = onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(type)).inRoot(isDialog())
            // The list before it takes a moment to go: each picker is waited for by what only it has.
            fun checkSealed(type: Class<out View>) = eventually {
                picker(type).check { view, missing ->
                    if (missing != null) throw missing
                    assertSealed(true, view!!.rootView)
                }
            }
            // A tap under load can be taken for a long press, which chooses nothing: it is tried until the picker is there.
            eventually {
                runCatching { onView(withText("Pick a time")).inRoot(isDialog()).perform(click()) }
                picker(android.widget.DatePicker::class.java).check { view, missing ->
                    if (missing != null) throw missing
                    assertSealed(true, view!!.rootView)
                }
            }
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            checkSealed(android.widget.TimePicker::class.java)
        }
    }

    @Test
    fun theListOfAccountsInNewChatIsSealed() {
        launch<NewChatActivity>().use {
            eventually { onView(withId(R.id.account)).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }
            onView(withId(R.id.account)).perform(click())
            onView(isRoot()).inRoot(isDialog()).check { view, missing ->
                if (missing != null) throw missing
                assertSealed(true, view!!)
            }
            onView(withText("Fake")).inRoot(isDialog()).perform(click())
            eventually { onView(withText("Fake")).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }
        }
    }

    @Test
    fun theAssistantIsGivenNothing() {
        launch<SettingsActivity>().use {
            it.onActivity { screen ->
                val content = AssistContent().apply { intent = screen.intent; webUri = android.net.Uri.parse("um://chat/fake/f1") }
                screen.onProvideAssistContent(content)
                assertNull(content.intent)
                assertNull(content.webUri)
                val data = android.os.Bundle()
                screen.onProvideAssistData(data)
                assertTrue(data.isEmpty)
            }
        }
    }

    /** What TalkBack is, the tests' own automation says it is; an agent does not. */
    @Test
    fun anAgentPosingAsAnAccessibilityServiceReadsNothing() {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 35)
        val name = context.getString(R.string.settings_hide_screens)
        fun seen(flags: Int): List<AccessibilityNodeInfo> =
            instrumentation.getUiAutomation(flags).rootInActiveWindow?.findAccessibilityNodeInfosByText(name).orEmpty()
        launch<SettingsActivity>().use {
            try {
                eventually { assertTrue("a tool reads it", seen(0).isNotEmpty()) }
                assertTrue(seen(0).all { node -> node.isAccessibilityDataSensitive })
                assertEquals("an agent does not", 0, seen(NOT_A_TOOL).size)
                // So that the line above says something: with the seal off the same agent does read it.
                it.flip()
                eventually { assertTrue(seen(NOT_A_TOOL).isNotEmpty()) }
            } finally {
                instrumentation.getUiAutomation(0)
            }
        }
    }

    // Notifications

    private fun chats() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun posted(): Notification = eventually { chats().single().notification }
    private fun Notification.text(key: String) = extras.getCharSequence(key)?.toString()
    private fun Notification.title() = text(Notification.EXTRA_TITLE)

    private fun everythingIn(notification: Notification) = notification.extras.keySet().joinToString { key ->
        @Suppress("DEPRECATION") val value = notification.extras.get(key)
        key + "=" + if (value is Array<*>) value.joinToString() else value.toString()
    }

    private fun assertQuiet(notification: Notification, title: Int, network: String) {
        assertEquals(context.getString(title), notification.title())
        assertEquals(network, notification.text(Notification.EXTRA_SUB_TEXT))
        val all = everythingIn(notification)
        assertFalse(all, listOf("Carol", "Bob", "secret").any(all::contains))
        assertEquals(0, notification.actions?.size ?: 0)
        assertNotNull(notification.contentIntent)
    }

    private fun arrive(id: String = "m1", text: String = "secret words") = source.deliver("f1", id, text, System.currentTimeMillis())

    @Test
    fun aNotificationNamesOnlyTheNetworkByDefault() {
        openEngine()
        arrive()
        assertQuiet(posted(), R.string.notify_new_message, "Fake")
    }

    @Test
    fun aMessengerNotificationNamesItsNetworkToo() {
        openEngine()
        fake.deliver("c1", "m1", "secret words", System.currentTimeMillis())
        assertQuiet(posted(), R.string.notify_new_message, "Messenger")
    }

    @Test
    fun aMergedPersonNamesEveryNetworkOfItsLines() {
        openEngine()
        Inbox(listOf(EngineSource.messenger(fake))).chats()
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
        fake.linkChats("messenger", "c1", "fake", "f1")
        fake.deliver("c1", "m1", "secret one", System.currentTimeMillis())
        posted()
        arrive("m2", "secret two")
        eventually { assertQuiet(chats().single().notification, R.string.notify_new_message, "Messenger, Fake") }
    }

    @Test
    fun aReactionSaysOnlyThatItIsOne() {
        fake.add("c1", "mine", "secret question", 1000, fromMe = true, status = "sent")
        openEngine()
        fake.deliverReaction("c1", "mine", "❤️", "Carol")
        assertQuiet(posted(), R.string.notify_new_reaction, "Messenger")
    }

    @Test
    fun theTextSwitchQuietensWhatIsShownAndAReplyStillGoes() {
        settings.lockedNotificationText = true
        openEngine()
        arrive()
        assertTrue(everythingIn(posted()).contains("secret words"))
        val reply = posted().actions.single().actionIntent
        launch<SettingsActivity>().use { scenario ->
            scenario.onActivity {
                val column = LinearLayout(it).apply { orientation = LinearLayout.VERTICAL }
                LockScreenSection(SettingsKit(it), settings).build(column)
                PrivacySection(SettingsKit(it), settings).build(column)
                val lockScreen = column.findViewById<Switch>(R.id.settings_lock_text)
                assertTrue(lockScreen.isEnabled)
                column.findViewById<Switch>(R.id.settings_lock_notify).isChecked = false
                assertFalse("only matters with the text on", lockScreen.isEnabled)
            }
        }
        eventually { assertQuiet(posted(), R.string.notify_new_message, "Fake") }
        // The action taken before still sends what was typed.
        val typed = android.content.Intent().also {
            android.app.RemoteInput.addResultsToIntent(
                arrayOf(android.app.RemoteInput.Builder(Notifier.REPLY).build()), it,
                android.os.Bundle().apply { putCharSequence(Notifier.REPLY, "secret answer") },
            )
        }
        reply.send(context, 0, typed)
        eventually { assertEquals(listOf("secret answer"), source.messages("f1", 0).filter { it.fromMe }.map { it.body }) }
    }

    @Test
    fun aQuietNotificationGoesToNoChannelThatShowsTextOnTheLockScreen() {
        settings.lockScreenText = true
        openEngine()
        arrive()
        assertEquals("messages", posted().channelId)
    }

    @Test
    fun remindersAndCallsNameTheNetworkOnly() {
        OrganiseNotifier(context).reminder(ChatKey("telegram", "1"), "Carol Example")
        val reminder = eventually { manager.activeNotifications.single { it.id in OrganiseNotifier.IDS }.notification }
        assertEquals("Telegram", reminder.text(Notification.EXTRA_SUB_TEXT))
        assertFalse(everythingIn(reminder).contains("Carol"))
    }

    @Test
    fun theRingScreenKeepsTheNameWhileTheAppIsNotLocked() {
        launch<RingActivity>(RingActivity.intent(context, "fake", "call1", "Carol Example", false)).use {
            it.onActivity { screen -> assertEquals("Carol Example", screen.findViewById<TextView>(R.id.ring_name).text.toString()) }
            it.sealed(true)
        }
    }
    // What an app with notification access reads: all of it, shown or not.

    private fun dump(value: Any?): String = when (value) {
        null -> ""
        is android.os.Bundle -> @Suppress("DEPRECATION") value.keySet().joinToString { "$it=" + dump(value.get(it)) }
        is Array<*> -> value.joinToString { dump(it) }
        is Iterable<*> -> value.joinToString { dump(it) }
        is android.app.Person -> "${value.name} ${value.uri} ${value.key}"
        else -> value.toString()
    }

    private fun dump(notification: Notification): String = listOf(
        dump(notification.extras), notification.group, notification.sortKey, notification.shortcutId, notification.channelId,
        notification.tickerText, notification.locusId,
        notification.actions.orEmpty().joinToString { "${it.title} ${dump(it.extras)} ${it.remoteInputs?.joinToString { input -> "${input.label} ${dump(input.extras)}" }}" },
        notification.publicVersion?.let(::dump),
    ).joinToString(" | ")

    private fun heard(): String = manager.activeNotifications.joinToString("\n") {
        "${it.tag} | ${it.key} | ${it.groupKey} | ${it.overrideGroupKey} | ${dump(it.notification)}"
    }

    private fun assertSaysNoneOfIt(count: Int) {
        val heard = eventually {
            val shown = manager.activeNotifications.filter { it.id != Notifier.SUMMARY && it.tag != null }
            assertEquals(heard(), count, shown.size)
            heard()
        }
        for (secret in listOf("Zofia", "secret", "555000")) assertFalse("$secret in $heard", heard.contains(secret))
    }

    /** A chat whose name, number and message ids are all to be kept. */
    private val number = "48555000111"
    private val zofia = ChatKey("fake", number)

    private fun addZofia() {
        source.addChat(number, "Zofia Example")
        fake.addChat(number, "Zofia Example")
        fake.add(number, "wamid555000222", "secret question", 1000, fromMe = true, status = "sent")
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test
    fun aListenerLearnsNothingFromAMessageAReactionAndAFailedReply() {
        addZofia()
        openEngine()
        source.deliver(number, "wamid555000444", "secret words", System.currentTimeMillis())
        assertSaysNoneOfIt(1)
        fake.deliverReaction(number, "wamid555000222", "❤️", "Zofia")
        assertSaysNoneOfIt(2)
        onMain { Engine.notifier!!.replyFailed(Slot.Chat(zofia), "secret answer", "Not sent to Zofia") }
        eventually { assertTrue(heard(), heard().contains(context.getString(R.string.notify_may_not_have_been_sent))) }
        assertSaysNoneOfIt(2)
    }

    @Test
    fun aListenerLearnsNothingFromAReminderAScheduledMessageAndACall() {
        addZofia()
        openEngine()
        val due = OrganiseNotifier(context)
        due.reminder(zofia, "Zofia Example")
        due.waiting(ScheduledMessage(zofia, "sched555000555", "secret", 1000, ScheduleState.LATE, "secret reason"), "Zofia Example", "Fake")
        onMain { Engine.notifier!!.onEvent(SourceEvent("call", zofia, "call555000666", false, "ringing")) }
        assertSaysNoneOfIt(3)
    }

    @Test
    fun theWordsOfAReplyThatFailedOutlastTheProcessAndComeBackOnce() {
        addZofia()
        openEngine()
        val slot = Slot.Chat(zofia)
        onMain { Engine.notifier!!.replyFailed(slot, "secret answer", "why") }
        assertSaysNoneOfIt(1)
        // As a new process does: all of it from what is on the disk.
        Engine.reset()
        useFake(fake, source)
        openEngine()
        assertEquals("secret answer", Notifier.unsentText(context, slot)?.toString())
        assertNull(Notifier.unsentText(context, slot))
    }

    @Test
    fun whatAnOlderVersionPostedUnderTheChatsAddressIsTakenAway() {
        manager.createNotificationChannel(android.app.NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val old = Notification.Builder(context, "messages").setSmallIcon(R.drawable.ic_stat_pigeon).setContentTitle("Zofia").build()
        manager.notify("um://chat/fake/$number", Notifier.CHAT_NOTIFICATION, old)
        manager.notify("sched555000555", 6, old)
        eventually { assertEquals(2, manager.activeNotifications.count { it.tag != null }) }
        openEngine()
        eventually { assertEquals(0, manager.activeNotifications.count { it.tag != null }) }
    }

}
