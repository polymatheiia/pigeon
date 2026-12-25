package dev.polymatheiia.pigeon

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ThreadTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    /** What is typed to another person is not for a password manager, which would be shown it. */
    @Test
    fun theMessageFieldIsNotOfferedToAutofill() {
        openThread().use { scenario ->
            scenario.onActivity { assertEquals(false, it.findViewById<android.widget.EditText>(R.id.text).isImportantForAutofill) }
        }
    }

    private fun openThread(): ActivityScenario<ThreadActivity> {
        useFake(fake)
        return ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))
    }

    @Test
    fun openingShowsTheMessageAndMarksItRead() {
        openThread().use {
            shows("hello there")
            eventually { assertEquals(listOf("c1"), fake.markedRead) }

            fake.deliver("c1", "m2", "still there?", 2000)
            shows("still there?")
            eventually { assertEquals(listOf("c1", "c1"), fake.markedRead) }
        }
    }

    /** Messenger may say that a chat is unread without giving its messages: opening it is all the owner can do. */
    @Test
    fun openingAnUnreadChatWithNoMessagesMarksItRead() {
        fake.addChat("c2", "Carol Example", unread = true)
        useFake(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c2"), "Carol Example")).use {
            eventually { assertEquals(listOf("c2"), fake.markedRead) }
        }
    }

    @Test
    fun openingAReadChatWithNoMessagesTellsNothing() {
        fake.addChat("c2", "Carol Example")
        useFake(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c2"), "Carol Example")).use {
            shows("via Messenger")
            assertEquals(emptyList<String>(), fake.markedRead)
        }
    }

    @Test
    fun sendsOnceAndShowsHowItWent() {
        openThread().use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("yo")
            shows("sent")
            assertEquals(listOf("yo"), fake.sent)
            onView(withId(R.id.text)).check(matches(withText("")))
            // A message of one's own does not call for another receipt.
            assertEquals(listOf("c1"), fake.markedRead)
        }
    }

    @Test
    fun aSendThatFailsAfterTheScreenWasRecreatedKeepsTheTextAndSaysWhy() {
        fake.hang = java.util.concurrent.CountDownLatch(1)
        fake.sendFailure = "no network"
        openThread().use { scenario ->
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("keep me"))
            onView(withId(R.id.send)).perform(click())
            onView(withId(R.id.text)).check(matches(withText("")))
            scenario.recreate()
            fake.hang!!.countDown()
            eventually {
                onView(withId(R.id.text)).check(matches(withText("keep me")))
                onView(withId(R.id.error)).check(matches(withText(org.hamcrest.Matchers.containsString("no network"))))
            }
        }
    }

    @Test
    fun showsFailedAndUnknownSends() {
        fake.add("c1", "m2", "lost", 2000, fromMe = true, status = "failed")
        fake.add("c1", "m3", "who knows", 3000, fromMe = true, status = "unknown")
        openThread().use {
            shows("failed")
            shows("unknown")
        }
    }

    @Test
    fun aRefusedSendKeepsTheText() {
        fake.sendFailure = "no connection"
        openThread().use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("no connection")
            onView(withId(R.id.text)).check(matches(withText("yo")))
        }
    }

    @Test
    fun aSendTheEngineHoldsBackForSpeedKeepsTheTextAndSaysToWait() {
        fake.sendFailure = "${dev.polymatheiia.pigeon.mobile.Mobile.ErrCodeSendRate}: sending too fast: wait a moment"
        openThread().use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("again"))
            onView(withId(R.id.send)).perform(click())
            shows("Sending too fast. Wait a moment, then send again.")
            onView(withId(R.id.text)).check(matches(withText("again")))
            // Not the generic failure, and the engine's own words are not a second line.
            onView(withText(org.hamcrest.Matchers.containsString("Something went wrong"))).check(doesNotExist())
            onView(withText(org.hamcrest.Matchers.containsString("Details"))).check(doesNotExist())
        }
    }

    /** Stored pages come first; only then is the network asked. */
    @Test
    fun scrollingUpLoadsStoredThenOlder() {
        fake.add("c1", "m2", "two", 2000)
        fake.add("c1", "m3", "three", 3000)
        openThread().use {
            shows("three")
            onView(withText("hello there")).check(doesNotExist())
            assertEquals(0, fake.olderRequests)

            onView(withId(R.id.messages)).perform(swipeDown())
            shows("hello there")
            assertEquals(0, fake.olderRequests)

            onView(withId(R.id.messages)).perform(swipeDown())
            shows("Beginning of history")
            eventually { assertEquals(1, fake.olderRequests) }
            onView(withId(R.id.messages)).perform(swipeDown())
            assertEquals(1, fake.olderRequests)
        }
    }

    /** Messages the network stamped alike must not be skipped between two pages. */
    @Test
    fun scrollingUpSkipsNothingStampedAlike() {
        for (id in listOf("m2", "m3", "m4", "m5")) fake.add("c1", id, "same $id", 2000)
        openThread().use {
            shows("same m5")
            onView(withText("same m3")).check(doesNotExist())

            onView(withId(R.id.messages)).perform(swipeDown())
            shows("same m3")
            shows("same m2")
        }
    }

    /** An unsend or an edit reaches a message that sits in an older page, not just in the newest one. */
    @Test
    fun unsendAndEditReachOlderPages() {
        fake.add("c1", "m2", "two", 2000)
        fake.add("c1", "m3", "three", 3000)
        fake.add("c1", "m4", "four", 4000)
        openThread().use {
            shows("four")
            onView(withText("two")).check(doesNotExist())
            onView(withId(R.id.messages)).perform(swipeDown())
            shows("two")
            shows("hello there")

            fake.unsend("c1", "m1")
            eventually { onView(withText("hello there")).check(doesNotExist()) }
            fake.edit("c1", "m2", "two, fixed")
            shows("two, fixed")
            onView(withText("two")).check(doesNotExist())
            shows("four")
        }
    }

    @Test
    fun aHaltedSessionShowsTheReasonAndNoSendBox() {
        fake.haltedCode = "checkpoint"
        openThread().use {
            shows("hello there")
            shows(Halts.banner("checkpoint", "Messenger").toString())
            onView(withId(R.id.send_box)).check(matches(withEffectiveVisibility(Visibility.GONE)))
            onView(withId(R.id.messages)).perform(swipeDown())
            assertEquals(0, fake.olderRequests)
            assertEquals(emptyList<String>(), fake.markedRead)
        }
    }

    @Test
    fun aHaltedMessengerLeavesTheOtherNetworkUsable() {
        fake.haltedCode = "checkpoint"
        val other = FakeSource().apply {
            addChat("c1", "Carol Example")
            deliver("c1", "o1", "from elsewhere", 2000)
        }
        useFake(fake, other)
        val key = ChatKey("fake", "c1")
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, "Carol Example")).use {
            shows("from elsewhere")
            eventually { onView(withId(R.id.send_box)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.halt)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        }
    }

    @Test
    fun aHaltedThreadStillClearsUnread() {
        fake.addChat("c2", "Una Unread", unread = true)
        fake.add("c2", "u1", "seen offline", 2000)
        fake.haltedCode = "checkpoint"
        useFake(fake)
        val key = ChatKey("messenger", "c2")
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, "Una Unread")).use {
            shows("seen offline")
            eventually { assertEquals(false, parseChats(fake.chats(), "messenger").first { it.key == key }.unread) }
            onView(withId(R.id.error)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        }
    }

    private val textJSON = """{"id":"m1","chatID":"c1","senderID":"bob","senderName":"Bob","body":"hi","status":"","timestampMS":5,"fromMe":false}"""

    @Test
    fun aTextMessageHasNoMedia() {
        val message = parseMessages("[$textJSON]").single()
        assertEquals("hi", message.body)
        assertEquals(null, message.media)
    }

    @Test
    fun aMessageCarriesItsMedia() {
        val json = """{"id":"m2","chatID":"c1","senderID":"bob","senderName":"Bob","body":"holiday.jpg","status":"sent",
            "timestampMS":6,"fromMe":true,
            "media":{"kind":"voice","name":"v.ogg","mime":"audio/ogg","size":1234,"path":"/data/media/ab","width":0,"height":0,"durationMS":4500}}"""
        val (text, voice) = parseMessages("[$textJSON,$json]")
        assertEquals(null, text.media)
        assertEquals(
            Media(MediaKind.VOICE, "v.ogg", "audio/ogg", 1234, "/data/media/ab", durationMS = 4500),
            voice.media,
        )
        assertEquals("holiday.jpg", voice.body)
    }

    @Test
    fun mediaWithoutAFileYetHasNoPathAndKindsMapOneToOne() {
        val json = """{"id":"m3","chatID":"c1","senderID":"bob","senderName":"Bob","body":"","status":"","timestampMS":7,"fromMe":false,
            "media":{"kind":"photo","name":"a.jpg","mime":"image/jpeg","size":10,"path":"","width":640,"height":480,"durationMS":0}}"""
        val media = parseMessages("[$json]").single().media!!
        assertEquals("", media.path)
        assertEquals(640, media.width)
        assertEquals(480, media.height)
        for (kind in listOf("photo", "video", "voice", "audio", "file")) {
            assertEquals(kind, MediaKind.valueOf(kind.uppercase()).name.lowercase())
        }
    }

    @Test
    fun theGroupWarningIsToldByItsPrefix() {
        assertEquals(true, IllegalStateException("$GROUP_MAYBE_CREATED the group may exist already").groupMaybeCreated())
        assertEquals(false, IllegalStateException("no connection").groupMaybeCreated())
    }
}
