package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import org.hamcrest.CoreMatchers.allOf
import android.widget.EditText
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private fun absent(text: String) = eventually { onView(withText(text)).check(doesNotExist()) }

/** One thread per person across networks: Anna writes on Messenger and on a second network, "Fake". */
class OneThreadTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Anna")
        add("c1", "m1", "see you at six?", 2000)
        addChat("c2", "Bob")
        add("c2", "m9", "hi", 500)
    }
    private val other = FakeSource().apply {
        addChat("f1", "Anna")
        addStored("f1", "f-m1", "running late", 3000)
    }

    @Before
    fun clear() {
        showTextInNotifications()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
    }

    private fun start() {
        useFake(fake, other)
        // Both chats are known as people before they are linked, as the inbox does when it loads.
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
    }

    private fun link() {
        start()
        fake.linkChats("messenger", "c1", "fake", "f1")
    }

    private fun person() = fake.personOf("messenger", "c1")

    private fun thread(): ActivityScenario<ChatListActivity> {
        val scenario = launch<ChatListActivity>()
        shows("Anna")
        onView(withText("Anna")).perform(click())
        // The line under the title comes with the first load. The reply chip is there before it, and a menu opened
        // that early has none of the person's entries.
        eventually { onView(withId(R.id.via)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
        return scenario
    }

    private fun bodies(activity: ThreadActivity): List<String> {
        val list = activity.findViewById<ListView>(R.id.messages)
        return (0 until list.count).map { (list.getItemAtPosition(it) as Message).body }
    }

    private fun chip() = onView(withId(R.id.target))

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }

    // The inbox

    @Test
    fun linkedChatsAreOneRowWithBothNetworks() {
        link()
        launch<ChatListActivity>().use {
            // One row: a second would make the text ambiguous.
            shows("Anna")
            described("Fake, Messenger")
            shows("running late")
            shows("Bob")
            absent("see you at six?")
        }
    }

    @Test
    fun unlinkedChatsStayTwoRows() {
        start()
        launch<ChatListActivity>().use {
            shows("running late")
            shows("see you at six?")
        }
    }

    @Test
    fun aPersonIsUnreadIfAnyLinkedChatIs() {
        fake.addChat("c1", "Anna", unread = false)
        link()
        launch<ChatListActivity>().use {
            shows("Anna")
            onView(withText("Anna")).check(matches(typeface(Typeface.NORMAL)))
            other.deliver("f1", "f-m2", "hello?", 4000, notify = false)
            eventually { onView(withText("Anna")).check(matches(typeface(Typeface.BOLD))) }
        }
    }

    @Test
    fun anArchivedChatLeavesTheRowButStaysInTheThread() {
        link()
        other.addChat("f2", "Anna", unread = true, archived = true)
        other.addStored("f2", "a-m1", "from the archive", 9000)
        fake.linkChat("fake", "f2", false)
        fake.linkChats("messenger", "c1", "fake", "f2")
        launch<ChatListActivity>().use { scenario ->
            shows("Anna")
            shows("running late")
            absent("from the archive")
            onView(withText("Anna")).check(matches(typeface(Typeface.NORMAL)))
            onView(withText("Anna")).perform(click())
            eventually { onView(withId(R.id.target)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            shows("from the archive")
        }
    }

    // The thread

    @Test
    fun everyMessageSaysWhichNetworkItCameOn() {
        link()
        thread().use {
            shows("see you at six?")
            shows("running late")
            eventually {
                onView(allOf(withId(R.id.network_label), withText("Messenger"))).check(matches(isDisplayed()))
                onView(allOf(withId(R.id.network_label), withText("Fake"))).check(matches(isDisplayed()))
            }
        }
    }

    @Test
    fun theThreadIsOrderedByTimeWhateverTheNetwork() {
        link()
        other.addStored("f1", "f-m0", "first of all", 1000)
        val scenario = ActivityScenario.launch<ThreadActivity>(personIntent())
        scenario.use {
            shows("running late")
            eventually {
                var found = emptyList<String>()
                it.onActivity { activity -> found = bodies(activity) }
                assertEquals(listOf("see you at six?", "running late"), found.filter { body -> body != "first of all" })
            }
        }
    }

    @Test
    fun aLoadThatEndsAfterThePauseDoesNotMarkThePersonOnScreen() {
        link()
        val gate = java.util.concurrent.CountDownLatch(1)
        other.messagesGate = gate
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            it.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            assertEquals(emptySet<ChatKey>(), Engine.onScreenPerson)
            gate.countDown()
            // The load ends in the background: wait until the title shows, then look.
            eventually {
                var title = ""
                it.onActivity { activity -> title = activity.findViewById<TextView>(R.id.title).text.toString() }
                assertEquals("Anna", title)
            }
            SystemClock.sleep(500)
            assertEquals(emptySet<ChatKey>(), Engine.onScreenPerson)
        }
    }

    private fun personIntent(): Intent {
        fake.networkChanged(other.network, "[${other.chats().single().toMemberJSON()}]")
        val rows = parsePeopleRows(fake.people())
        return ThreadActivity.personIntent(context, rows.first { it.members.size > 1 })
    }

    // Where a reply goes

    /** The merged thread with the chip on Messenger by default, Messenger having been written on last. */
    private fun startsOnMessenger(): ActivityScenario<ThreadActivity> {
        fake.add("c1", "m2", "still there?", 5000)
        link()
        val scenario = ActivityScenario.launch<ThreadActivity>(personIntent())
        eventually { chip().check(matches(withText("Messenger"))) }
        eventually { onView(withId(R.id.send_box)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
        return scenario
    }

    private fun moveChip(to: String) {
        chip().perform(click())
        onView(withText(to)).inRoot(isDialog()).perform(click())
        eventually { chip().check(matches(withText(to))) }
    }

    @Test
    fun aStoppedNetworkTakesNothingWhenChosenAndTheChipCanBeMovedBack() {
        other.currentState = SourceState(stopped = "checkpoint")
        startsOnMessenger().use {
            moveChip("Fake")
            eventually { onView(withId(R.id.composer_row)).check(matches(withEffectiveVisibility(Visibility.GONE))) }
            moveChip("Messenger")
            eventually { onView(withId(R.id.composer_row)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
        }
    }

    @Test
    fun aSendCanBeScheduledWhereTheChosenChatsNetworkTakesThat() {
        val real = TimePick.picker
        var asked = 0
        TimePick.picker = { _, _, _ -> asked++ }
        try {
            other.takesSchedules = false
            // Fake wrote last, so it is where the chip starts.
            link()
            ActivityScenario.launch<ThreadActivity>(personIntent()).use {
                eventually { chip().check(matches(withText("Fake"))) }
                moveChip("Messenger")
                onView(withId(R.id.text)).perform(replaceText("later"))
                onView(withId(R.id.send)).perform(androidx.test.espresso.action.ViewActions.longClick())
                eventually { assertEquals(1, asked) }
            }
        } finally {
            TimePick.picker = real
        }
    }

    @Test
    fun theChipNamesTheNetworkTheyWroteOnLastAndASendGoesThere() {
        link()
        thread().use {
            eventually { chip().check(matches(withText("Fake"))) }
            onView(withId(R.id.text)).perform(replaceText("on my way"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("f1" to "on my way"), other.sent) }
            assertEquals(emptyList<String>(), fake.sent)
        }
    }

    @Test
    fun aSendEndsTheSnoozeOfEveryChatOfThePerson() {
        link()
        // Snoozing a person snoozes each of their chats.
        fake.snooze("messenger", "c1", fake.nowMS + 3_600_000)
        fake.snooze("fake", "f1", fake.nowMS + 3_600_000)
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            eventually { chip().check(matches(withText("Fake"))) }
            onView(withId(R.id.text)).perform(replaceText("on my way"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("f1" to "on my way"), other.sent) }
            eventually { assertEquals(emptySet<Pair<String, String>>(), fake.snoozes.keys.toSet()) }
        }
    }

    @Test
    fun aStoppedNetworkIsNotWhereTheChipStartsWhileAnotherOneOfThePersonRuns() {
        link()
        other.currentState = SourceState(stopped = "checkpoint")
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            // They wrote on Fake last, but Fake is stopped.
            eventually { chip().check(matches(withText("Messenger"))) }
            eventually { onView(withId(R.id.send_box)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
        }
    }

    @Test
    fun theChipSwitchesTheNetwork() {
        link()
        thread().use {
            chip().perform(click())
            onView(withText("Messenger")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
            chip().check(matches(withText("Messenger")))
            onView(withId(R.id.text)).perform(replaceText("by chat"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("by chat"), fake.sent) }
            assertTrue(other.sent.isEmpty())
        }
    }

    @Test
    fun aChipPickedByHandSurvivesARotation() {
        link()
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            eventually { chip().check(matches(withText("Fake"))) }
            chip().perform(click())
            onView(withText("Messenger")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
            chip().check(matches(withText("Messenger")))
            it.recreate()
            eventually { chip().check(matches(withText("Messenger"))) }
        }
    }

    @Test
    fun theChipStaysWhileThereIsADraftAndMovesAgainWithoutOne() {
        link()
        thread().use {
            chip().check(matches(withText("Fake")))
            onView(withId(R.id.text)).perform(replaceText("half a thought"))
            fake.deliver("c1", "m2", "answer me here", 9000)
            shows("answer me here")
            // Messenger is where they wrote last now, but the draft is for the network it was started on.
            chip().check(matches(withText("Fake")))

            onView(withId(R.id.text)).perform(replaceText(""))
            fake.deliver("c1", "m3", "and again", 9500)
            shows("and again")
            eventually { chip().check(matches(withText("Messenger"))) }
        }
    }

    @Test
    fun aSendToAChatThatIsNotTheirsIsRefusedBeforeAnythingIsSent() {
        link()
        val data = Uri.parse("um://chat/person/${person()}?n=messenger&c=c2")
        val intent = Intent(context, ReplyReceiver::class.java).setData(data)
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder("reply").build()), intent, Bundle().apply { putCharSequence("reply", "to the wrong Bob") },
        )
        openEngine()
        context.sendBroadcast(intent)
        eventually { assertEquals(1, fake.refusedTargets.size) }
        assertEquals(emptyList<String>(), fake.sent)
        assertTrue(other.sent.isEmpty())
    }

    // Linking by hand and suggestions

    @Test
    fun theChatMenuLinksToAPerson() {
        start()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Anna")).use {
            shows("see you at six?")
            onView(withId(R.id.more)).perform(click())
            onView(withText("Link to person")).perform(click())
            // The people other than this chat's own.
            shows("Bob")
            // On the emulator an injected tap on this list sometimes never reaches the activity (no touch event arrives
            // at it, measured, with the window on top and focused). The row's own click is what the test is about, so it
            // is run directly, until the confirm dialog is there. The dialog is asked for by kind, because the activity
            // behind it keeps window focus for a moment.
            eventually {
                onView(withId(R.id.list)).perform(clickRow("Bob"))
                onView(withText("Link")).inRoot(isDialog()).check(matches(isDisplayed()))
            }
            onView(withText("Link")).inRoot(isDialog()).perform(click())
            eventually { assertEquals(listOf(listOf("messenger", "c1", "messenger", "c2")), fake.linkCalls) }
        }
    }

    @Test
    fun suggestionsShowBothChatsAndLinkOnlyWhenTheOwnerSaysSo() {
        start()
        launch<ChatListActivity>().use {
            shows("running late")
            openMenu()
            onView(withId(R.id.suggestions)).perform(click())
            shows("Same name")
            shows("Anna (Fake)\nrunning late")
            shows("Anna (Messenger)\nsee you at six?")
            assertTrue(fake.linkCalls.isEmpty())
            onView(withId(R.id.link)).perform(click())
            onView(withText("Link")).perform(click())
            eventually { assertEquals(setOf(setOf("messenger", "c1"), setOf("fake", "f1")), fake.linkCalls.single().chunked(2).map { it.toSet() }.toSet()) }
            shows("Nothing to suggest")
        }
    }

    @Test
    fun aDismissedSuggestionDoesNotComeBack() {
        start()
        launch<ChatListActivity>().use {
            shows("running late")
            openMenu()
            onView(withId(R.id.suggestions)).perform(click())
            shows("Same name")
            onView(withId(R.id.dismiss)).perform(click())
            shows("Nothing to suggest")
        }
        launch<SuggestionsActivity>().use {
            shows("Nothing to suggest")
        }
        assertTrue(fake.linkCalls.isEmpty())
    }

    @Test
    fun unlinkingGivesTheChatItsOwnConversationAgain() {
        link()
        thread().use {
            onView(withId(R.id.more)).perform(click())
            onView(withText("Unlink Anna (Fake)")).inRoot(isDialog()).perform(click())
            eventually { onView(withText("Unlink")).inRoot(isDialog()).perform(click()) }
            eventually { assertEquals(listOf("f1"), fake.splitCalls) }
        }
        launch<ChatListActivity>().use {
            shows("running late")
            shows("see you at six?")
        }
    }

    @Test
    fun theOwnerChoosesTheNameOfThePerson() {
        link()
        thread().use {
            onView(withId(R.id.more)).perform(click())
            eventually { onView(withText("Choose name")).inRoot(isDialog()).perform(click()) }
            onView(withText("Typed name")).perform(click())
            onView(isAssignableFrom(EditText::class.java)).inRoot(isDialog()).perform(replaceText("Anna K"))
            onView(withText("Save")).perform(click())
            eventually { onView(withId(R.id.title)).check(matches(withText("Anna K"))) }
        }
        launch<ChatListActivity>().use {
            shows("Anna K")
            absent("Anna")
        }
    }

    @Test
    fun aPictureIsAskedForOnlyOnceItsRowIsOnScreen() {
        link()
        val file = java.io.File(context.cacheDir, "anna.png")
        android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).apply {
            file.outputStream().use { compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        other.pictures["f1"] = file.path
        assertTrue(other.pictureAsks.isEmpty())
        launch<ChatListActivity>().use {
            // The picture of a row is that of its newest chat.
            eventually { assertEquals(listOf("f1"), other.pictureAsks) }
            // The other row keeps its initial.
            eventually {
                it.onActivity { activity ->
                    val list = activity.findViewById<android.view.ViewGroup>(R.id.chats)
                    val shown = (0 until list.childCount).mapNotNull { i -> list.getChildAt(i).findViewById<android.widget.ImageView>(R.id.picture)?.drawable }
                    assertEquals(1, shown.count { drawable -> drawable is android.graphics.drawable.BitmapDrawable })
                }
            }
            assertTrue(fake.pictureAsks.isEmpty() || fake.pictureAsks == listOf("c2"))
        }
    }

    // Older messages

    @Test
    fun aChatThatCannotGoFurtherBackHoldsTheThreadUntilItHasLoaded() {
        link()
        fake.add("c1", "m0a", "much earlier", 1000)
        fake.add("c1", "m0b", "earlier", 1500)
        ActivityScenario.launch<ThreadActivity>(personIntent()).use { scenario ->
            shows("running late")
            shows("earlier")
            absent("much earlier")
            assertTrue(other.olderAsked.isEmpty())
            // Fake has nothing older stored, so it holds the thread until its network has been asked.
            onView(withId(R.id.messages)).perform(swipeDown())
            eventually { assertEquals(listOf("f1"), other.olderAsked) }
            shows("much earlier")
            scenario.onActivity { activity ->
                assertEquals(listOf("much earlier", "earlier", "see you at six?", "running late"), bodies(activity))
            }
        }
    }

    // Notifications

    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single()
        val filled = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence("reply", text) })
        action.actionIntent.send(context, 0, filled)
    }

    @Test
    fun oneNotificationForThePersonWhicheverNetworkWrote() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        eventually { assertEquals(listOf("um://chat/person/${person()}"), posted().map { addressOfTag(it.tag) }) }
        fake.deliver("c1", "m2", "hello from Messenger", 5000)
        eventually {
            val notification = posted().single().notification
            assertEquals(2, notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size)
            assertEquals("Fake, Messenger", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        }
    }

    /** The reply goes to Messenger, the network that wrote first; a line of the other network is in it all the same. */
    @Test
    fun loggingOutANetworkTakesAPersonsNotificationThatHasItsLines() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        fake.deliver("c1", "m2", "hello from Messenger", 4000)
        eventually { assertEquals(1, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 5000)
        eventually { assertEquals(2, posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size) }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { Engine.notifier!!.forget("fake") }

        eventually { assertEquals(0, posted().size) }
    }

    /** Two accounts number their messages alike: one line must not take the other's place. */
    @Test
    fun messagesNumberedAlikeOnTwoNetworksAreBothSaid() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "m2", "hello from Fake", 4000)
        eventually { assertEquals(1, posted().size) }
        fake.deliver("c1", "m2", "hello from Messenger", 5000)
        eventually { assertEquals(2, posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size) }
    }

    @Test
    fun theReplyActionNamesItsNetworkAndKeepsItsFirstTargetWhileTheNotificationStays() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        eventually { assertEquals(1, posted().size) }
        assertEquals("Reply on Fake", posted().single().notification.actions.single().title.toString())
        val first = posted().single().notification

        // A later message on another network updates the text, and a reply started before still goes to Fake.
        fake.deliver("c1", "m2", "hello from Messenger", 5000)
        eventually { assertEquals(2, posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size) }
        assertEquals("Reply on Fake", posted().single().notification.actions.single().title.toString())

        reply(first, "typed on the first one")
        eventually { assertEquals(listOf("f1" to "typed on the first one"), other.sent) }
        assertEquals(emptyList<String>(), fake.sent)
    }

    @Test
    fun aReplyDoesNotReadAChatOfThePersonWhoseNewMessageItHasNotSeen() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        fake.deliver("c1", "m2", "hello from Messenger", 5000)
        eventually { assertEquals(2, posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size) }
        val first = posted().single().notification
        // While the reply goes out, Messenger gets one more that nobody has seen.
        other.whileSending = { fake.deliver("c1", "m3", "not seen yet", 6000) }

        reply(first, "ok")
        eventually { assertEquals(listOf("f1" to "ok"), other.sent) }
        eventually { assertEquals(listOf("f1"), other.markedRead) }
        SystemClock.sleep(500)
        assertEquals(emptyList<String>(), fake.markedRead)
    }

    @Test
    fun aPersonsNotificationStaysWhenTheEngineCannotSayWhoThePeopleAre() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        eventually { assertEquals(listOf("um://chat/person/${person()}"), posted().map { addressOfTag(it.tag) }.map { it.substringBefore('?') }) }

        // Bob writes, and the person's chats cannot be listed meanwhile: nobody read Anna's.
        fake.peopleError = "the engine is busy"
        fake.deliver("c2", "m10", "hi again", 9000)
        eventually { assertEquals(2, posted().size) }
        SystemClock.sleep(1000)
        assertTrue(posted().any { addressOfTag(it.tag).startsWith("um://chat/person/") })
    }

    @Test
    fun aReactionIsInTheNotificationOfThePersonNotOfTheChat() {
        link()
        fake.add("c1", "mine", "see you", 1500, fromMe = true, status = "sent")
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        fake.deliverReaction("c1", "mine", "❤️", "Anna")
        eventually { assertEquals(1, posted().size) }
        assertTrue(addressOfTag(posted().single().tag).startsWith("um://chat/person/"))

        // A message on the other network joins it, and taking the reaction back takes its line away.
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        eventually { assertEquals(2, posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size) }
        assertEquals(1, posted().size)
        fake.removeReaction("c1", "mine", "❤️")
        eventually {
            assertEquals(
                listOf("hello from Fake"),
                posted().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.map { (it as Bundle).getCharSequence("text").toString() },
            )
        }
    }

    @Test
    fun aMutedNetworkStaysSilentWhileTheOthersNotify() {
        other.addChat("f1", "Anna", muted = true)
        other.addStored("f1", "f-m1", "running late", 3000)
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "quiet one", 4000)
        fake.deliver("c1", "m2", "loud one", 5000)
        eventually { assertEquals(1, posted().size) }
        val notification = posted().single().notification
        val lines = notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
        assertEquals(1, lines.size)
        assertEquals("loud one", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("Reply on Messenger", notification.actions.single().title.toString())
    }

    @Test
    fun openingThePersonsThreadReadsEveryChatAndTakesTheNotificationAway() {
        link()
        openEngine()
        manager.cancelAll()
        eventually { assertEquals(0, posted().size) }
        other.deliver("f1", "f-m2", "hello from Fake", 4000)
        fake.deliver("c1", "m2", "hello from Messenger", 5000)
        eventually { assertEquals(1, posted().size) }
        thread().use {
            eventually { assertEquals(listOf("f1"), other.markedRead) }
            eventually { assertTrue(fake.markedRead.contains("c1")) }
            eventually { assertEquals(0, posted().size) }
        }
    }

    private fun clickRow(name: String) = object : androidx.test.espresso.ViewAction {
        override fun getConstraints() = isAssignableFrom(ListView::class.java)
        override fun getDescription() = "click the row of $name"
        override fun perform(uiController: androidx.test.espresso.UiController, view: android.view.View) {
            val list = view as ListView
            val position = (0 until list.count).first { (list.getItemAtPosition(it) as PersonRow).name == name }
            val child = list.getChildAt(position - list.firstVisiblePosition)
            check(list.performItemClick(child, position, list.adapter.getItemId(position))) { "no click listener" }
        }
    }

    private fun typeface(style: Int) = object : org.hamcrest.TypeSafeMatcher<android.view.View>() {
        override fun describeTo(description: org.hamcrest.Description) {
            description.appendText("typeface $style")
        }

        override fun matchesSafely(view: android.view.View) = (view as TextView).typeface?.style == style
    }
}
