package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Reactions, quotes, editing and unsending on the thread screen. */
class ThreadActionsTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "see you at six?", 1000)
        add("c1", "m2", "mine to change", 2000, fromMe = true, status = "sent")
        allow("m1", react = true, reply = true)
        allow("m2", react = true, reply = true, edit = true, unsend = true)
    }

    private fun openThread(): ActivityScenario<ThreadActivity> {
        useFake(fake)
        return ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))
    }

    private fun press(text: String) {
        shows(text)
        onView(withText(text)).perform(longClick())
    }

    @Test
    fun reactingFromTheMenuReactsAndShowsTheReaction() {
        openThread().use {
            press("see you at six?")
            eventually { onView(withContentDescription("React \uD83D\uDC4D")).perform(click()) }
            eventually { assertEquals(listOf("m1" to "\uD83D\uDC4D"), fake.reacted) }
            shows("\uD83D\uDC4D")
            // Tapping it again takes it back.
            press("see you at six?")
            eventually { onView(withContentDescription("React \uD83D\uDC4D")).perform(click()) }
            eventually { assertEquals(listOf("m1" to "\uD83D\uDC4D"), fake.unreacted) }
        }
    }

    @Test
    fun replyingSendsTheReplyAndTheQuoteShows() {
        openThread().use {
            press("see you at six?")
            eventually { onView(withText("Reply")).perform(click()) }
            shows("Replying to Bob: see you at six?")
            onView(withId(R.id.text)).perform(replaceText("yes"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("m1" to "yes"), fake.replied) }
            // The bar is cleared, and the reply shows its quote.
            onView(withId(R.id.action_bar)).check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            eventually { onView(withText("Bob\nsee you at six?")).check(matches(isDisplayed())) }
        }
    }

    @Test
    fun editingFillsTheBoxAndSendsTheNewText() {
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).check(matches(withText("mine to change")))
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("m2" to "mine to fix"), fake.edited) }
            shows("sent \u00b7 edited")
            assertEquals(emptyList<String>(), fake.sent)
        }
    }

    @Test
    fun unsendingAsksFirst() {
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Unsend")).perform(click()) }
            shows("Unsend this message? Everyone sees that you unsent it.")
            onView(withText("Cancel")).perform(click())
            assertEquals(emptyList<String>(), fake.unsentIDs)
            press("mine to change")
            eventually { onView(withText("Unsend")).perform(click()) }
            eventually { onView(withText("Unsend")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click()) }
            eventually { assertEquals(listOf("m2"), fake.unsentIDs) }
            shows("Message unsent")
        }
    }

    @Test
    fun aMessageThatAllowsNothingOffersNoEdit() {
        fake.allow("m1", react = false, reply = false)
        openThread().use {
            press("see you at six?")
            eventually { onView(withText("Copy")).check(matches(isDisplayed())) }
            onView(withText("Edit")).check(doesNotExist())
            onView(withText("Reply")).check(doesNotExist())
            onView(withText("Unsend")).check(doesNotExist())
        }
    }

    /** Android 13 and later show a preview of what was copied, and some keyboards keep a history: neither for a message. */
    @Test
    fun aCopiedMessageIsMarkedSensitive() {
        openThread().use { screen ->
            press("see you at six?")
            eventually { onView(withText("Copy")).perform(click()) }
            screen.onActivity { activity ->
                val clip = activity.getSystemService(android.content.ClipboardManager::class.java).primaryClip!!
                assertEquals("see you at six?", clip.getItemAt(0).text.toString())
                assertEquals(true, clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE"))
            }
        }
    }

    @Test
    fun aRefusedActionShowsWhy() {
        fake.actionFailure = "Too late to edit"
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            shows("Too late to edit")
            // The text is back in the box to try again.
            eventually { onView(withId(R.id.text)).check(matches(withText("mine to fix"))) }
        }
    }

    @Test
    fun anEditHeldBackForSpeedKeepsTheTextAndSaysToWait() {
        fake.actionFailure = "${dev.polymatheiia.pigeon.mobile.Mobile.ErrCodeSendRate}: sending too fast: wait a moment"
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            shows("Sending too fast. Wait a moment, then send again.")
            eventually { onView(withId(R.id.text)).check(matches(withText("mine to fix"))) }
            shows("Editing: mine to change")
        }
    }

    /** The next send would otherwise put the new text over the old message. */
    @Test
    fun anEditThatFailsWhileSomethingElseIsTypedLeavesThatANewMessage() {
        val gate = java.util.concurrent.CountDownLatch(1)
        fake.actionGate = gate
        fake.actionFailure = "Too late to edit"
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            onView(withId(R.id.text)).perform(replaceText("something new"))
            gate.countDown()
            shows("Too late to edit")
            // Nothing typed is lost, and it is no edit any more.
            onView(withId(R.id.text)).check(matches(withText("mine to fix\nsomething new")))
            fake.actionFailure = null
            onView(withId(R.id.text)).perform(replaceText("something new"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("something new"), fake.sent) }
            assertEquals(emptyList<Pair<String, String>>(), fake.edited)
        }
    }

    @Test
    fun replyingWhileEditingDoesNotReplyWithTheOldText() {
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).check(matches(withText("mine to change")))
            press("see you at six?")
            eventually { onView(withText("Reply")).perform(click()) }
            shows("Replying to Bob: see you at six?")
            onView(withId(R.id.text)).check(matches(withText("")))
        }
    }

    @Test
    fun aTypedDraftComesBackAfterAnEdit() {
        openThread().use { scenario ->
            eventually { onView(withId(R.id.text)).perform(replaceText("half a thought")) }
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            scenario.recreate()
            eventually { onView(withId(R.id.action_cancel)).perform(click()) }
            onView(withId(R.id.text)).check(matches(withText("half a thought")))

            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("m2" to "mine to fix"), fake.edited) }
            onView(withId(R.id.text)).check(matches(withText("half a thought")))
        }
    }

    @Test
    fun anUnsendHeldBackForSpeedSaysToWaitInsteadOfFailing() {
        fake.actionFailure = "${dev.polymatheiia.pigeon.mobile.Mobile.ErrCodeSendRate}: sending too fast: wait a moment"
        openThread().use {
            press("mine to change")
            eventually { onView(withText("Unsend")).perform(click()) }
            eventually { onView(withText("Unsend")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click()) }
            shows("Sending too fast. Wait a moment, then send again.")
            onView(withText(org.hamcrest.Matchers.containsString("Something went wrong"))).check(doesNotExist())
        }
    }

    @Test
    fun anEditSurvivesARotationAndStaysAnEdit() {
        openThread().use { scenario ->
            press("mine to change")
            eventually { onView(withText("Edit")).perform(click()) }
            onView(withId(R.id.text)).check(matches(withText("mine to change")))
            scenario.recreate()
            shows("Editing: mine to change")
            onView(withId(R.id.text)).perform(replaceText("mine to fix"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("m2" to "mine to fix"), fake.edited) }
            assertEquals(emptyList<String>(), fake.sent)
        }
    }

    @Test
    fun aReplySurvivesARotationAndStaysAReply() {
        openThread().use { scenario ->
            press("see you at six?")
            eventually { onView(withText("Reply")).perform(click()) }
            shows("Replying to Bob: see you at six?")
            scenario.recreate()
            shows("Replying to Bob: see you at six?")
            onView(withId(R.id.text)).perform(replaceText("yes"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("m1" to "yes"), fake.replied) }
            assertEquals(emptyList<String>(), fake.sent)
        }
    }
}
