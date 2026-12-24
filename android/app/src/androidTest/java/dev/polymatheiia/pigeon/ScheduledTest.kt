package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ScheduledTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example", muted = true)
        add("c1", "m1", "hello there", 1000)
        addChat("c2", "Dan Example")
        add("c2", "m2", "newest", 3000)
    }
    private val other = FakeSource().apply {
        addChat("c1", "Carol Example")
        deliver("c1", "o1", "from elsewhere", 2000)
    }
    private val realPicker = TimePick.picker
    private val realArm = DueWork.arm
    private val realDisarm = DueWork.disarm
    private var chosenTime = System.currentTimeMillis() + 3_600_000
    private val armed = CopyOnWriteArrayList<Long>()
    private var disarmed = 0

    @Before fun start() {
        showTextInNotifications()
        TimePick.picker = { _, _, done -> done(chosenTime) }
        DueWork.arm = { _, at -> armed.add(at) }
        DueWork.disarm = { disarmed++ }
        manager.cancelAll()
        // Android sheds notifications that are posted faster than about five a second, across tests.
        android.os.SystemClock.sleep(1000)
    }

    @After fun end() {
        TimePick.picker = realPicker
        DueWork.arm = realArm
        DueWork.disarm = realDisarm
        Engine.reset()
        manager.cancelAll()
    }

    private fun thread(key: ChatKey = ChatKey("messenger", "c1"), name: String = "Bob Example") =
        androidx.test.core.app.ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, name))

    private fun runDue() {
        val done = java.util.concurrent.CountDownLatch(1)
        DueWork.run(context) { done.countDown() }
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
    }

    private fun posted(id: Int) = manager.activeNotifications.filter { it.id == id }

    /** The one notification of [id]: it is posted after the run's callback, so it is waited for, not read at once. */
    private fun postedOne(id: Int): android.service.notification.StatusBarNotification {
        eventually { assertEquals(1, posted(id).size) }
        return posted(id).single()
    }

    /** A barrier: the engine's threads and the main queue have run everything given to them so far. */
    private fun quiet() {
        engineIdle()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    // The thread

    @Test
    fun longPressOnSendSchedulesForThisChatAndSendsNothingNow() {
        useFake(fake)
        thread().use {
            onView(withId(R.id.text)).perform(replaceText("see you at six"))
            onView(withId(R.id.send)).perform(longClick())
            eventually { assertEquals(1, fake.scheduledRows.size) }
            val row = fake.scheduledRows.single()
            assertEquals("c1", row.getString("chatID"))
            assertEquals("see you at six", row.getString("body"))
            assertEquals(chosenTime, row.getLong("sendAtMS"))
            assertTrue(fake.sent.isEmpty())
            eventually { onView(withId(R.id.text)).check(matches(withText(""))) }
        }
    }

    @Test
    fun longPressWithNothingTypedSchedulesNothing() {
        useFake(fake)
        thread().use {
            shows("hello there")
            onView(withId(R.id.send)).perform(longClick())
            quiet()
            assertTrue(fake.scheduledRows.isEmpty())
        }
    }

    @Test
    fun aScheduleThatFailsKeepsTheText() {
        fake.scheduleFailure = "the chat is gone"
        useFake(fake)
        thread().use {
            onView(withId(R.id.text)).perform(replaceText("keep me"))
            onView(withId(R.id.send)).perform(longClick())
            shows("the chat is gone")
            eventually { onView(withId(R.id.text)).check(matches(withText("keep me"))) }
        }
    }

    @Test
    fun aNetworkThatCannotScheduleOffersNoSchedule() {
        val inner = FakeSource("plain", "Plain").also { it.addChat("p1", "Pat") }
        val plain = object : Source by inner {
            override val schedules: Schedulable? = null
        }
        useFake(fake)
        Engine.extraSources = listOf { _ -> plain }
        thread(ChatKey("plain", "p1"), "Pat").use {
            onView(withId(R.id.text)).perform(replaceText("x"))
            onView(withId(R.id.send)).perform(longClick())
            quiet()
            assertTrue(fake.scheduledRows.isEmpty())
            onView(withId(R.id.text)).check(matches(withText("x")))
        }
    }

    @Test
    fun scheduleGoesToTheNetworkOfTheOpenChat() {
        useFake(fake, other)
        thread(ChatKey("fake", "c1"), "Carol Example").use {
            onView(withId(R.id.text)).perform(replaceText("to carol"))
            onView(withId(R.id.send)).perform(longClick())
            eventually { assertEquals(1, other.scheduledList.size) }
            assertEquals(ChatKey("fake", "c1"), other.scheduledList.single().key)
            assertTrue(fake.scheduledRows.isEmpty())
        }
    }

    @Test
    fun sendingToASnoozedChatEndsTheSnoozeWithNoReminder() {
        useFake(fake)
        fake.snoozes["messenger" to "c1"] = FakeEngineApi.Snoozed(System.currentTimeMillis() + 3_600_000)
        thread().use {
            onView(withId(R.id.text)).perform(replaceText("back"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertTrue(fake.snoozes.isEmpty()) }
        }
    }

    @Test
    fun openingAWokenChatEndsItsPlaceAtTheTop() {
        useFake(fake)
        fake.snoozes["messenger" to "c1"] = FakeEngineApi.Snoozed(1, woken = true, reminded = true)
        thread().use { eventually { assertTrue(fake.snoozes.isEmpty()) } }
    }

    @Test
    fun openingAChatThatIsStillSnoozedLeavesTheSnooze() {
        useFake(fake)
        fake.snoozes["messenger" to "c1"] = FakeEngineApi.Snoozed(System.currentTimeMillis() + 3_600_000)
        thread().use {
            shows("hello there")
            assertEquals(1, fake.snoozes.size)
        }
    }

    // The scheduled screen

    private fun row(id: String, chat: String, body: String, at: Long, state: String = "scheduled", detail: String = "") {
        fake.scheduledRows.add(
            JSONObject().put("id", id).put("network", "messenger").put("chatID", chat).put("body", body)
                .put("sendAtMS", at).put("state", state).put("detail", detail).put("notified", false),
        )
    }

    @Test
    fun theScreenListsEveryNetworksMessagesSoonestFirst() {
        row("a", "c1", "later one", System.currentTimeMillis() + 7_200_000)
        useFake(fake, other)
        other.schedule("c1", "carol first", System.currentTimeMillis() + 3_600_000)
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("carol first"))).check(matches(isDisplayed())) }
            eventually { onView(withText(containsString("later one"))).check(matches(isDisplayed())) }
            eventually { onView(withText(containsString("Carol Example on Fake"))).check(matches(isDisplayed())) }
        }
    }

    @Test
    fun anEmptyScreenSaysSo() {
        useFake(fake)
        launch<ScheduledActivity>().use { shows("Nothing is scheduled.") }
    }

    /** Taps the row until its menu shows: a tap during a reload can land on nothing. */
    private fun openRow(text: String, item: String) = eventually {
        val menu = runCatching { onView(withText(item)).check(matches(isDisplayed())) }.isSuccess
        if (!menu) onView(withText(containsString(text))).perform(click())
        onView(withText(item)).check(matches(isDisplayed()))
    }

    @Test
    fun aMessageCanBeEditedMovedSentNowAndDeleted() {
        row("a", "c1", "edit me", System.currentTimeMillis() + 3_600_000)
        row("b", "c1", "move me", System.currentTimeMillis() + 3_700_000)
        row("c", "c1", "send me", System.currentTimeMillis() + 3_800_000)
        row("d", "c1", "delete me", System.currentTimeMillis() + 3_900_000)
        useFake(fake)
        launch<ScheduledActivity>().use {
            openRow("edit me", "Edit")
            onView(withText("Edit")).perform(click())
            onView(androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.EditText::class.java))
                .perform(replaceText("edited"))
            onView(withText("Save")).perform(click())
            eventually { assertEquals("edited", fake.scheduledRows.first { it.getString("id") == "a" }.getString("body")) }

            chosenTime += 5_000_000
            openRow("move me", "Move")
            onView(withText("Move")).perform(click())
            eventually { assertEquals(chosenTime, fake.scheduledRows.first { it.getString("id") == "b" }.getLong("sendAtMS")) }

            openRow("send me", "Send now")
            onView(withText("Send now")).perform(click())
            eventually { assertEquals(listOf("send me"), fake.scheduledSent) }

            openRow("delete me", "Delete")
            onView(withText("Delete")).perform(click())
            // Asked first: keeping it leaves it where it is.
            shows("Delete this scheduled message? It will not be sent.")
            onView(withText("Keep")).perform(click())
            assertTrue(fake.scheduledRows.any { it.getString("id") == "d" })
            openRow("delete me", "Delete")
            onView(withText("Delete")).perform(click())
            assertTrue(fake.scheduledRows.any { it.getString("id") == "d" })
            shows("Delete this scheduled message? It will not be sent.")
            onView(withText("Delete")).perform(click())
            eventually { assertEquals(listOf("a", "b"), fake.scheduledRows.map { it.getString("id") }) }
        }
    }

    @Test
    fun aMessageThatMayHaveGoneOffersOnlyDelete() {
        row("a", "c1", "maybe", System.currentTimeMillis() - 1000, state = "unknown")
        useFake(fake)
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("may not have gone"))).perform(click()) }
            shows("Delete")
            eventually { onView(withText("Send now")).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist()) }
        }
    }

    @Test
    fun aFailedActionIsShown() {
        row("a", "c1", "x", System.currentTimeMillis() + 3_600_000)
        useFake(fake)
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("Bob Example on Messenger"))).perform(click()) }
            fake.scheduledRows.clear()
            onView(withText("Delete")).perform(click())
            shows("Delete this scheduled message? It will not be sent.")
            onView(withText("Delete")).perform(click())
            eventually { onView(withId(R.id.scheduled_empty)).check(matches(isDisplayed())) }
        }
    }

    // Reminders and notices

    @Test
    fun aReminderComesOnceAtTheTimeEvenForAMutedChat() {
        useFake(fake)
        fake.snoozes["messenger" to "c1"] = FakeEngineApi.Snoozed(fake.nowMS + 60_000)
        runDue()
        assertTrue("not yet", posted(5).isEmpty())
        fake.nowMS += 120_000
        runDue()
        val shown = postedOne(5)
        assertEquals("um://chat/messenger/c1", addressOfTag(shown.tag))
        assertEquals("Bob Example", shown.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("reminders", shown.notification.channelId)
        manager.cancelAll()
        runDue()
        assertTrue("once", posted(5).isEmpty())
    }

    @Test
    fun aLateMessageIsToldWithThreeWaysOut() {
        row("a", "c1", "too late", System.currentTimeMillis() - 7_200_000, state = "late", detail = "it is over an hour late")
        useFake(fake)
        runDue()
        val shown = postedOne(6)
        assertEquals("um://scheduled/a", addressOfTag(shown.tag))
        assertEquals(listOf("Send now", "Move", "Delete"), shown.notification.actions.map { it.title.toString() })
        assertTrue(shown.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("over an hour late"))
        manager.cancelAll()
        runDue()
        assertTrue("told once", posted(6).isEmpty())
    }

    @Test
    fun aRestoredMessageIsToldAsRestoredAndOffersTheSameThreeWaysOut() {
        row("r", "c1", "from the backup", System.currentTimeMillis() - 7_200_000, state = "late", detail = "restored: check before sending")
        useFake(fake)
        runDue()
        val shown = postedOne(6)
        assertEquals(listOf("Send now", "Move", "Delete"), shown.notification.actions.map { it.title.toString() })
        val text = shown.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertEquals("Restored from a backup: check before sending.", text)
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("restored, was due"))).check(matches(isDisplayed())) }
            onView(withText(containsString("check before sending"))).check(matches(isDisplayed()))
            // Not the doubled colon of a late message that carries a restored detail.
            onView(withText(containsString("restored: check"))).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        }
    }

    @Test
    fun aMessageThatMayHaveGoneIsToldWithDeleteOnly() {
        row("a", "c1", "maybe", System.currentTimeMillis() - 1000, state = "unknown")
        useFake(fake)
        runDue()
        val shown = postedOne(6)
        assertEquals(listOf("Delete"), shown.notification.actions.map { it.title.toString() })
        assertTrue(shown.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("not be sent again"))
    }

    @Test
    fun theNoticeButtonsSendNowAndDelete() {
        row("a", "c1", "send from notice", System.currentTimeMillis() - 7_200_000, state = "late")
        row("b", "c1", "delete from notice", System.currentTimeMillis() - 7_200_000, state = "late")
        useFake(fake)
        runDue()
        fun press(id: String, what: String) = context.sendBroadcast(
            Intent(context, ScheduledActionReceiver::class.java)
                .setData(Uri.parse("um://scheduled/messenger/$id/$what")).setPackage(context.packageName),
        )
        press("a", "send")
        eventually { assertEquals(listOf("send from notice"), fake.scheduledSent) }
        press("b", "delete")
        eventually { assertTrue(fake.scheduledRows.isEmpty()) }
        assertEquals(listOf("send from notice"), fake.scheduledSent)
        eventually { assertTrue(posted(6).isEmpty()) }
    }

    @Test
    fun aSendNowThatFailsLeavesTheNoticeAndSaysWhy() {
        row("a", "c1", "send from notice", System.currentTimeMillis() - 7_200_000, state = "late")
        useFake(fake)
        runDue()
        eventually { assertEquals(1, posted(6).size) }
        fake.sendNowError = "no network"
        context.sendBroadcast(
            Intent(context, ScheduledActionReceiver::class.java)
                .setData(Uri.parse("um://scheduled/messenger/a/send")).setPackage(context.packageName),
        )
        eventually {
            val text = postedOne(6).notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
            assertTrue(text, text.contains("no network"))
        }
        assertTrue(fake.scheduledSent.isEmpty())
    }

    @Test
    fun theTimerSendsWhatIsDueOnEveryNetworkAndSetsTheNextAlarm() {
        row("a", "c1", "due now", fake.nowMS - 1000)
        row("b", "c1", "due later", fake.nowMS + 600_000)
        useFake(fake, other)
        other.nextDue = fake.nowMS + 900_000
        runDue()
        assertEquals(1, other.runDueCalls)
        assertEquals(listOf("due now"), fake.scheduledSent)
        assertEquals(fake.nowMS + 600_000, armed.last())
    }

    @Test
    fun theAlarmIsTheEarliestOfSnoozesAndSchedules() {
        useFake(fake, other)
        fake.snoozes["messenger" to "c2"] = FakeEngineApi.Snoozed(fake.nowMS + 300_000)
        other.nextDue = fake.nowMS + 100_000
        runDue()
        assertEquals(fake.nowMS + 100_000, armed.last())
    }

    @Test
    fun withNothingWaitingTheAlarmIsCancelled() {
        useFake(fake)
        runDue()
        assertTrue(armed.isEmpty())
        assertEquals(1, disarmed)
    }

    /** Sends [intent] as an ordered broadcast and waits for the receiver to finish; false when it is still held. */
    private fun finishedWithin(intent: Intent, ms: Long): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        context.sendOrderedBroadcast(
            intent.setPackage(context.packageName), null,
            object : android.content.BroadcastReceiver() { override fun onReceive(c: android.content.Context, i: Intent) = done.countDown() },
            null, 0, null, null,
        )
        return done.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    @Test
    fun aReceiverWaitingForTheNetworkIsLetGoBeforeTheSystemKillsIt() {
        row("a", "c1", "send from notice", System.currentTimeMillis() - 7_200_000, state = "late")
        useFake(fake)
        runDue()
        ReceiverWork.giveUpMs = 600
        fake.hang = java.util.concurrent.CountDownLatch(1)
        try {
            val action = Intent(context, ScheduledActionReceiver::class.java).setData(Uri.parse("um://scheduled/messenger/a/send"))
            assertTrue("Send now is let go", finishedWithin(action, 5000))
            assertTrue("the timer is let go", finishedWithin(Intent(context, DueAlarmReceiver::class.java), 5000))
        } finally {
            ReceiverWork.giveUpMs = ReceiverWork.GIVE_UP_MS
            fake.hang?.countDown()
        }
    }
}
