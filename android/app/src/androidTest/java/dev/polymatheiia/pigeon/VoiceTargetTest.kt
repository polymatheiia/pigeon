package dev.polymatheiia.pigeon

import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * A voice message in a person's merged thread is made for, and goes to, the chat it was started for.
 *
 * These grant the microphone, which stays granted for the whole run. The class is named to run after
 * SendMediaTest, which asks for the permission as on a fresh install.
 */
class VoiceTargetTest {
    @get:Rule val permission = notifications()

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

    private fun chip() = onView(withId(R.id.target))

    private fun personIntent(): Intent {
        fake.networkChanged(other.network, "[${other.chats().single().toMemberJSON()}]")
        val rows = parsePeopleRows(fake.people())
        return ThreadActivity.personIntent(context, rows.first { it.members.size > 1 })
    }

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

    private fun allowMicrophone() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun aVoiceMessageIsRecordedAsTheChosenChatsNetworkTakesIt() {
        allowMicrophone()
        other.voice = VoiceFormat.OGG_OPUS
        startsOnMessenger().use {
            moveChip("Fake")
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            SystemClock.sleep(1800)
            onView(withId(R.id.record_stop)).perform(click())
            eventually { assertEquals(listOf(VoiceFormat.OGG_OPUS.mime), other.sentFiles.map { file -> file.mime }) }
        }
    }

    @Test
    fun aRecordingStaysWithTheChatItWasStartedForWhenSomeoneElseWritesMeanwhile() {
        allowMicrophone()
        other.voice = VoiceFormat.OGG_OPUS
        startsOnMessenger().use {
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            other.deliver("f1", "f-m2", "hello?", 9000, notify = false)
            shows("hello?")
            SystemClock.sleep(1800)
            onView(withId(R.id.record_stop)).perform(click())
            eventually { assertEquals(1, fake.sentFiles.size + other.sentFiles.size) }
            assertEquals(emptyList<Any>(), other.sentFiles.toList())
        }
    }

    @Test
    fun aReplyMadeWhileRecordingDoesNotRedirectTheRecording() {
        allowMicrophone()
        other.voice = VoiceFormat.OGG_OPUS
        fake.allow("m1", reply = true)
        // Fake wrote last, so it is where the chip starts.
        link()
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            eventually { chip().check(matches(withText("Fake"))) }
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            onView(withText("see you at six?")).perform(longClick())
            eventually { onView(withText("Reply")).perform(click()) }
            SystemClock.sleep(1800)
            onView(withId(R.id.record_stop)).perform(click())
            eventually { assertEquals(1, fake.sentFiles.size + other.sentFiles.size) }
            assertEquals(listOf(VoiceFormat.OGG_OPUS.mime), other.sentFiles.map { file -> file.mime })
        }
    }

    @Test
    fun theBoxComesBackWhenTheNetworkBeingRecordedForStops() {
        allowMicrophone()
        // Fake wrote last, so it is where the chip starts.
        link()
        ActivityScenario.launch<ThreadActivity>(personIntent()).use {
            eventually { chip().check(matches(withText("Fake"))) }
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            other.currentState = SourceState(stopped = "checkpoint")
            other.deliver("f1", "f-m2", "hello?", 9000, notify = false)
            eventually { chip().check(matches(withText("Messenger"))) }
            eventually { onView(withId(R.id.recording_box)).check(matches(withEffectiveVisibility(Visibility.GONE))) }
            eventually { onView(withId(R.id.composer_row)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
        }
    }

    @Test
    fun aStoppedChatPickedByAReplyDuringARecordingTakesNothingOnceItIsCancelled() {
        allowMicrophone()
        other.currentState = SourceState(stopped = "checkpoint")
        other.addStored("f1", "f-m2", "answer this", 4000, mayReply = true)
        startsOnMessenger().use {
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            onView(withText("answer this")).perform(longClick())
            eventually { onView(withText("Reply")).perform(click()) }
            onView(withId(R.id.record_cancel)).perform(click())
            eventually { chip().check(matches(withText("Fake"))) }
            eventually { onView(withId(R.id.composer_row)).check(matches(withEffectiveVisibility(Visibility.GONE))) }
        }
    }

    @Test
    fun aStoppedNetworkDoesNotMoveTheChipToSms() {
        val sms = FakeSource("sms", "SMS").apply {
            addChat("s1", "Anna")
            addStored("s1", "s-m1", "text me", 1000)
        }
        useFake(fake, other, sms)
        // Without the role the screen takes the SMS network away as it opens.
        SmsRole.heldForTest = true
        fake.linkChat("fake", "f1", false)
        fake.linkChat("sms", "s1", false)
        fake.linkChats("fake", "f1", "sms", "s1")
        other.currentState = SourceState(stopped = "checkpoint")
        for (source in listOf(other, sms)) fake.networkChanged(source.network, "[${source.chats().single().toMemberJSON()}]")
        val row = parsePeopleRows(fake.people()).first { it.members.size > 1 }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.personIntent(context, row)).use {
            shows("running late")
            // Sending by SMS is the owner's choice: it is not encrypted and may cost.
            eventually { chip().check(matches(withText("Fake"))) }
            // Still there once everything has loaded, with SMS among the choices.
            SystemClock.sleep(3000)
            chip().check(matches(withText("Fake")))
            // The owner can still move it there by hand.
            chip().perform(click())
            onView(withText("SMS")).inRoot(isDialog()).check(matches(isDisplayed()))
        }
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    @Test
    fun unsentWordsComeBackUnderTheChatTheyWereFor() {
        val sms = FakeSource("sms", "SMS").apply {
            addChat("s1", "Anna")
            addStored("s1", "s-m1", "text me", 1000)
        }
        useFake(fake, other, sms)
        SmsRole.heldForTest = true
        fake.linkChat("fake", "f1", false)
        fake.linkChat("sms", "s1", false)
        fake.linkChats("fake", "f1", "sms", "s1")
        for (source in listOf(other, sms)) fake.networkChanged(source.network, "[${source.chats().single().toMemberJSON()}]")
        val row = parsePeopleRows(fake.people()).first { it.members.size > 1 }
        onMain { Drafts.failed(Slot.Person(row.personID), Drafts.Draft("by text", null, null, IllegalStateException("no"), ChatKey("sms", "s1"))) }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.personIntent(context, row)).use {
            shows("running late")
            // Not where the chip would go by itself.
            SystemClock.sleep(3000)
            chip().check(matches(withText("SMS")))
        }
    }
}
