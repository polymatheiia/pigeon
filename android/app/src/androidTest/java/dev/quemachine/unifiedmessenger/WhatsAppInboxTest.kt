package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ListView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val hidden = matches(withEffectiveVisibility(Visibility.GONE))
private val present = matches(withEffectiveVisibility(Visibility.VISIBLE))

/** Two WhatsApp accounts beside Messenger, as the screens see them. */
class WhatsAppInboxTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val messenger = FakeEngineApi().apply { addChat("c1", "Bob Messenger") }
    private val wa1 = FakeSource("whatsapp1", "WhatsApp 1").apply { addChat("c1", "Ann One") }
    private val wa2 = FakeSource("whatsapp2", "WhatsApp 2").apply { addChat("c1", "Cy Two") }

    @Before
    fun start() {
        NewChat.reset()
        manager.cancelAll()
        eventually { assertEquals(0, manager.activeNotifications.count { it.id == Notifier.CHAT_NOTIFICATION }) }
        // Android sheds posts above 5 a second, and counts across tests.
        SystemClock.sleep(1000)
    }

    @After
    fun clean() {
        NewChat.reset()
        manager.cancelAll()
    }

    private fun thread(source: FakeSource, id: String, name: String) =
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey(source.network, id), name))

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun tags() = posted().map { it.tag }.sorted()

    @Test
    fun threadNamesTheSendingAccount() {
        useFake(messenger, wa1, wa2)
        thread(wa2, "c1", "Cy Two").use {
            shows("via WhatsApp 2")
            shows("Cy Two")
        }
        thread(wa1, "c1", "Ann One").use { shows("via WhatsApp 1") }
    }

    @Test
    fun eachAccountShowsItsOwnHalt() {
        wa1.currentState = SourceState(stopped = "checkpoint")
        useFake(messenger, wa1, wa2)
        launch<ChatListActivity>().use {
            shows("Stopped: checkpoint. Nothing more is sent to WhatsApp 1.")
            // Nothing is said about the others.
            onView(withText("Stopped: checkpoint. Nothing more is sent to WhatsApp 2.")).check(doesNotExist())
            shows("Bob Messenger")
            shows("Ann One")
            shows("Cy Two")
        }
        // The stopped account cannot be sent to; the others can.
        thread(wa1, "c1", "Ann One").use {
            shows("via WhatsApp 1")
            eventually { onView(withId(R.id.send_box)).check(hidden) }
        }
        thread(wa2, "c1", "Cy Two").use {
            eventually { onView(withId(R.id.send_box)).check(present) }
            onView(withId(R.id.text)).perform(replaceText("hi"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("c1" to "hi"), wa2.sent) }
        }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Messenger")).use {
            eventually { onView(withId(R.id.send_box)).check(present) }
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("yo"), messenger.sent) }
        }
        assertTrue(wa1.sent.isEmpty())
    }

    @Test
    fun requestsFromBothAccountsAreInRequests() {
        wa1.addChat("c9", "Stranger One", unread = true, request = true)
        wa1.deliver("c9", "r1", "hello you", 1000, notify = false)
        wa2.addChat("c9", "Stranger Two", unread = true, request = true)
        wa2.deliver("c9", "r2", "do I know you?", 2000, notify = false)
        useFake(messenger, wa1, wa2)
        launch<ChatListActivity>().use {
            shows("Requests (2)")
            onView(withText("Stranger One")).check(doesNotExist())
            onView(withText("Stranger Two")).check(doesNotExist())
            onView(withId(R.id.filter_unread)).perform(click())
            onView(withText("Stranger Two")).check(doesNotExist())
            onView(withId(R.id.filter_requests)).perform(click())
            shows("Stranger One")
            shows("Stranger Two")
            onView(withText("Bob Messenger")).check(doesNotExist())
        }
        thread(wa2, "c9", "Stranger Two").use {
            shows("do I know you?")
            eventually { onView(withId(R.id.request_box)).check(present) }
            onView(withId(R.id.send_box)).check(hidden)
            onView(withId(R.id.accept)).perform(click())
            eventually { onView(withId(R.id.send_box)).check(present) }
            assertEquals(listOf("c9"), wa2.accepted)
            assertTrue(wa1.accepted.isEmpty())
            assertTrue(messenger.accepted.isEmpty())
        }
    }

    @Test
    fun strangerDoesNotNotify() {
        wa1.addChat("c9", "Stranger", request = true)
        useFake(messenger, wa1, wa2)
        openEngine()
        wa1.deliver("c9", "r1", "hello you", 1000, notify = true)
        // Long enough for a post that was wrongly made.
        SystemClock.sleep(1500)
        assertEquals(emptyList<String>(), tags())

        // A chat that is not a request does.
        wa1.deliver("c1", "m1", "hi", 2000, notify = true)
        eventually { assertEquals(listOf("um://chat/whatsapp1/c1"), tags()) }
    }

    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single()
        val filled = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence("reply", text) })
        action.actionIntent.send(context, 0, filled)
    }

    @Test
    fun notificationNamesTheAccountAndRepliesToIt() {
        useFake(messenger, wa1, wa2)
        openEngine()
        wa1.deliver("c1", "m1", "from one", 1000)
        wa2.deliver("c1", "m2", "from two", 2000)
        eventually { assertEquals(listOf("um://chat/whatsapp1/c1", "um://chat/whatsapp2/c1"), tags()) }

        val one = posted().single { it.tag == "um://chat/whatsapp1/c1" }.notification
        assertEquals("WhatsApp 1", one.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        val two = posted().single { it.tag == "um://chat/whatsapp2/c1" }.notification
        assertEquals("WhatsApp 2", two.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())

        reply(one, "ok")
        eventually { assertEquals(listOf("c1" to "ok"), wa1.sent) }
        assertEquals(listOf("c1"), wa1.markedRead)
        assertTrue(wa2.sent.isEmpty())
        assertTrue(messenger.sent.isEmpty())
    }

    private fun allowMicrophone() {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .grantRuntimePermission(context.packageName, android.Manifest.permission.RECORD_AUDIO)
    }

    private fun recordAndSend(source: FakeSource, name: String): FakeSource.SentFile {
        allowMicrophone()
        useFake(messenger, wa1, wa2)
        thread(source, "c1", name).use { scenario ->
            eventually { onView(withId(R.id.mic)).check(present) }
            eventually { scenario.onActivity { assertTrue(it.findViewById<View>(R.id.mic).isEnabled) } }
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }
            SystemClock.sleep(1800)
            scenario.onActivity { it.findViewById<View>(R.id.record_stop).performClick() }
            eventually { assertEquals(1, source.sentFiles.size) }
        }
        return source.sentFiles.single()
    }

    @Test
    fun whatsAppVoiceIsOggOpus() {
        wa1.voice = VoiceFormat.OGG_OPUS
        var head = ByteArray(0)
        wa1.whileSending = { head = java.io.File(wa1.sentFiles.single().path).inputStream().use { it.readNBytes(4) } }
        val sent = recordAndSend(wa1, "Ann One")
        assertEquals(MediaKind.VOICE, sent.kind)
        assertEquals("audio/ogg; codecs=opus", sent.mime)
        assertEquals("voice.ogg", sent.name)
        // An Ogg file starts with its page marker.
        assertEquals("OggS", String(head, Charsets.US_ASCII))
    }

    @Test
    fun otherNetworksKeepMp4Voice() {
        wa1.voice = VoiceFormat.OGG_OPUS
        val sent = recordAndSend(wa2, "Cy Two")
        assertEquals("audio/mp4", sent.mime)
        assertEquals("voice.m4a", sent.name)
        assertTrue(wa1.sentFiles.isEmpty())
    }

    @Test
    fun groupAndDirectBothOpen() {
        wa1.addChat("g1", "The Group", isGroup = true)
        wa1.deliver("g1", "g-m1", "hello group", 1000, notify = false)
        wa1.deliver("c1", "d-m1", "hello direct", 2000, notify = false)
        useFake(messenger, wa1, wa2)
        launch<ChatListActivity>().use {
            shows("The Group")
            onView(withText("The Group")).perform(click())
            shows("hello group")
            shows("via WhatsApp 1")
            androidx.test.espresso.Espresso.pressBack()
            shows("Ann One")
            onView(withText("Ann One")).perform(click())
            shows("hello direct")
            eventually { onView(withId(R.id.send_box)).check(present) }
        }
    }

    // A thread of WhatsApp media loads as Messenger's does.

    private val photo = Media(MediaKind.PHOTO, "p.jpg", "image/jpeg", 1000, "", 640, 480)
    private val voice = Media(MediaKind.VOICE, "v.ogg", "audio/ogg", 100, "", durationMS = 4500)
    private val video = Media(MediaKind.VIDEO, "clip.mp4", "video/mp4", 5_000_000, "")
    private val file = Media(MediaKind.FILE, "report.pdf", "application/pdf", 20_000, "")

    private fun inRow(text: String, id: Int): Matcher<View> =
        allOf(withId(id), isDescendantOfA(allOf(withParent(isAssignableFrom(ListView::class.java)), hasDescendant(withText(text)))))

    @Test
    fun mediaKindsLoadAsInMessenger() {
        wa1.deliver("c1", "p1", "", 1000, notify = false, media = photo)
        wa1.deliver("c1", "v1", "", 2000, notify = false, media = voice)
        wa1.deliver("c1", "w1", "", 3000, notify = false, media = video)
        wa1.deliver("c1", "f1", "", 4000, notify = false, media = file)
        useFake(messenger, wa1, wa2)
        thread(wa1, "c1", "Ann One").use {
            eventually { assertEquals(setOf("p1", "v1"), wa1.fetched.toSet()) }
            shows("clip.mp4")
            shows("report.pdf")
            SystemClock.sleep(700)
            assertEquals(setOf("p1", "v1"), wa1.fetched.toSet())

            onView(inRow("clip.mp4", R.id.media_action)).check(matches(withText("Download"))).perform(click())
            eventually { assertEquals(setOf("p1", "v1", "w1"), wa1.fetched.toSet()) }
            onView(inRow("report.pdf", R.id.media_action)).check(matches(withText("Download")))
        }
        assertTrue(wa2.fetched.isEmpty())
    }

    @Test
    fun newChatGoesToTheChosenAccount() {
        wa1.people = listOf(Person("p-ann", "Ann Person"))
        wa2.people = listOf(Person("p-ann", "Ann Person"))
        useFake(messenger, wa1, wa2)
        ActivityScenario.launch(NewChatActivity::class.java).use {
            // More than one account takes chats: which one is asked.
            eventually { onView(withId(R.id.account)).check(present) }
            onView(withId(R.id.account)).perform(click())
            onView(withText("WhatsApp 2")).perform(click())

            onView(withId(R.id.query)).perform(replaceText("Ann"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Ann Person")
            onView(withText("Ann Person")).perform(click())
            eventually { assertEquals(listOf("p-ann"), wa2.started) }
        }
        assertEquals(emptyList<String>(), wa1.started)
        assertEquals(emptyList<String>(), wa1.searched)
        assertEquals(listOf("Ann"), wa2.searched)
        assertTrue(messenger.started.isEmpty())
    }

    @Test
    fun noChoiceOfAccountWhenOnlyMessenger() {
        useFake(messenger)
        ActivityScenario.launch(NewChatActivity::class.java).use {
            SystemClock.sleep(700)
            onView(withId(R.id.account)).check(hidden)
        }
    }
}
