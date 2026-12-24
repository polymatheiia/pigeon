package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAssertion
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withParent
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

private const val ASK = "Ask me first"

class MediaTest {
    @get:Rule val permission = notifications()

    private val engine = FakeEngineApi()
    private val source = FakeSource().apply { addChat("c1", "Carol Example") }
    private val key = ChatKey("fake", "c1")
    private val made = mutableListOf<File>()

    @After
    fun cleanUp() {
        made.forEach { it.delete() }
    }

    private fun open(): ActivityScenario<ThreadActivity> {
        useFake(engine, source)
        return ActivityScenario.launch(ThreadActivity.intent(context, key, "Carol Example"))
    }

    /** A file where the engine keeps them and as it keeps them: sealed. */
    private fun stored(name: String, bytes: ByteArray): String {
        val dir = File(context.filesDir, "engine/media").apply { mkdirs() }
        return File(dir, name + Vault.SUFFIX).also { Vault.write(context, it) { out -> out.write(bytes) }; made += it }.path
    }

    private fun deliver(id: String, ts: Long, media: Media) = source.deliver("c1", id, "", ts, notify = false, media = media)

    private val photo = Media(MediaKind.PHOTO, "p.jpg", "image/jpeg", 1000, "")
    private val voice = Media(MediaKind.VOICE, "v.ogg", "audio/ogg", 100, "", durationMS = 4500)
    private val video = Media(MediaKind.VIDEO, "clip.mp4", "video/mp4", 5_000_000, "")
    private val file = Media(MediaKind.FILE, "report.pdf", "application/pdf", 20_000, "")

    /** A view in the row of the message that shows this text. */
    private fun inRow(text: String, id: Int): Matcher<View> =
        allOf(withId(id), isDescendantOfA(allOf(withParent(isAssignableFrom(ListView::class.java)), hasDescendant(withText(text)))))

    private fun ThreadActivity.all(id: Int): List<View> {
        val found = mutableListOf<View>()
        fun walk(view: View) {
            if (view.id == id) found += view
            if (view is ViewGroup) (0 until view.childCount).forEach { walk(view.getChildAt(it)) }
        }
        walk(findViewById(R.id.messages))
        return found.filter { it.visibility == View.VISIBLE }
    }

    private val notShown = ViewAssertion { view, _ -> assertFalse(view?.isShown == true) }

    /** Nothing more is on its way: the engine queues are drained (a barrier, not a sleep). */
    private fun settles() = engineIdle()

    @Test
    fun photoAndVoiceFetchWhenShown() {
        deliver("p1", 1000, photo)
        deliver("v1", 2000, voice)
        open().use {
            eventually { assertEquals(setOf("p1", "v1"), source.fetched.toSet()) }
            settles()
            assertEquals(2, source.fetched.size)
        }
    }

    @Test
    fun offScreenPhotoIsNotFetched() {
        deliver("p0", 1000, photo)
        repeat(60) { source.deliver("c1", "t$it", "line $it", 2000L + it, notify = false) }
        deliver("p1", 9000, photo)
        open().use { scenario ->
            eventually { assertEquals(listOf("p1"), source.fetched.toList()) }
            settles()
            assertEquals(listOf("p1"), source.fetched.toList())

            scenario.onActivity { it.findViewById<ListView>(R.id.messages).setSelection(0) }
            eventually { assertTrue("p0" in source.fetched) }
        }
    }

    @Test
    fun videoAndFileWaitForTap() {
        deliver("v1", 1000, video)
        deliver("f1", 2000, file)
        open().use {
            shows("clip.mp4")
            shows("report.pdf")
            settles()
            assertEquals(emptyList<String>(), source.fetched.toList())

            onView(inRow("clip.mp4", R.id.media_action)).check(matches(withText("Download"))).perform(click())
            eventually { assertEquals(listOf("v1"), source.fetched.toList()) }
            eventually { onView(inRow("clip.mp4", R.id.media_action)).check(matches(withText("Open"))) }
            settles()
            assertEquals(listOf("v1"), source.fetched.toList())

            onView(inRow("report.pdf", R.id.media_action)).perform(click())
            eventually { assertEquals(listOf("v1", "f1"), source.fetched.toList()) }
        }
    }

    @Test
    fun failedFetchShowsRetryAndDoesNotRepeat() {
        source.fetchError = "boom"
        deliver("p1", 1000, photo)
        open().use {
            shows("Unavailable. Tap to retry")
            settles()
            assertEquals(1, source.fetched.size)

            source.fetchError = null
            onView(withText("Unavailable. Tap to retry")).perform(click())
            eventually { assertEquals(2, source.fetched.size) }
            eventually { onView(withText("Unavailable. Tap to retry")).check(notShown) }
        }
    }

    /** A file on a server that would see the phone's address is fetched only after the owner's yes to that. */
    @Test
    fun aFileThatNeedsApprovalIsAskedAboutOnlyOnATap() {
        source.needsApproval += "p1"
        deliver("p1", 1000, photo)
        open().use {
            shows("Unavailable. Tap to retry")
            settles()
            onView(withText(ASK)).check(doesNotExist())

            onView(withText("Unavailable. Tap to retry")).perform(click())
            eventually { onView(withText(ASK)).inRoot(isDialog()).check(matches(isDisplayed())) }
            onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
            settles()
            assertEquals(emptyList<String>(), source.approved.toList())

            onView(withText("Unavailable. Tap to retry")).perform(click())
            eventually { onView(withText(ASK)).inRoot(isDialog()).check(matches(isDisplayed())) }
            onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
            eventually { assertEquals(listOf("p1"), source.approved.toList()) }
            eventually { onView(withText("Unavailable. Tap to retry")).check(notShown) }
        }
    }

    // Two accounts of one network number their messages alike: nothing may be told apart by the ID alone.

    private val second = FakeSource("fake2", "Fake 2").apply { addChat("c1", "Carol Too") }

    /** The person thread of the chat "c1" of both. */
    private fun person(): ActivityScenario<ThreadActivity> {
        useFake(engine, source, second)
        for (of in listOf(source, second)) engine.networkChanged(of.network, "[${of.chats().single().toMemberJSON()}]")
        engine.linkChats("fake", "c1", "fake2", "c1")
        val row = parsePeopleRows(engine.people()).single { it.members.size > 1 }
        return ActivityScenario.launch(ThreadActivity.personIntent(context, row))
    }

    @Test
    fun aDownloadGoesToTheAccountOfTheRowAndItsFailureIsNotTheOthers() {
        source.deliver("c1", "p1", "", 1000, notify = false, media = file.copy(name = "one.pdf"))
        second.deliver("c1", "p1", "", 2000, notify = false, media = file.copy(name = "two.pdf"))
        source.fetchError = "boom"
        person().use {
            eventually { onView(inRow("one.pdf", R.id.media_action)).perform(click()) }
            eventually { onView(inRow("one.pdf", R.id.media_status)).check(matches(withText("Unavailable. Tap to retry"))) }
            settles()
            assertEquals(listOf("p1") to emptyList<String>(), source.fetched.toList() to second.fetched.toList())

            onView(inRow("two.pdf", R.id.media_action)).check(matches(withText("Download"))).perform(click())
            eventually { onView(inRow("two.pdf", R.id.media_action)).check(matches(withText("Open"))) }
            assertEquals(listOf("p1") to listOf("p1"), source.fetched.toList() to second.fetched.toList())
            onView(inRow("one.pdf", R.id.media_status)).check(matches(withText("Unavailable. Tap to retry")))
        }
    }

    @Test
    fun anOlderPageKeepsAMessageNumberedLikeOneOfTheOtherAccount() {
        source.addStored("c1", "m1", "the old one", 10)
        source.addStored("c1", "m2", "the middle one", 40)
        second.addStored("c1", "m1", "the new one", 50)
        source.pageLimit = 1
        person().use { scenario ->
            shows("the new one")
            onView(withId(R.id.load_older)).perform(click())
            eventually {
                scenario.onActivity {
                    val list = it.findViewById<ListView>(R.id.messages)
                    assertEquals(
                        listOf("the old one", "the middle one", "the new one"),
                        (0 until list.count).map { at -> (list.getItemAtPosition(at) as Message).body },
                    )
                }
            }
        }
    }

    private fun ThreadActivity.notes(text: String) = all(R.id.media_status).count { (it as TextView).text.toString() == text }

    /** A failed automatic fetch is the account's business: nothing asks for the file again but a tap. */
    @Test
    fun aFailedAutomaticFetchIsNotAskedAgainWhenTheThreadIsRecreatedOrReopened() {
        source.fetchError = "boom"
        deliver("p1", 1000, photo)
        deliver("v1", 2000, voice)
        open().use { scenario ->
            eventually { scenario.onActivity { assertEquals(2, it.notes("Unavailable. Tap to retry")) } }
            assertEquals(setOf("p1", "v1"), source.fetched.toSet())
            settles()
            assertEquals(2, source.fetched.size)

            scenario.recreate()
            eventually { scenario.onActivity { assertEquals(2, it.notes("Unavailable. Tap to retry")) } }
            settles()
            assertEquals("a recreated screen asks again", 2, source.fetched.size)

            scenario.recreate()
            settles()
            assertEquals(2, source.fetched.size)
        }
        // Left and opened again, with the process going on.
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, "Carol Example")).use { scenario ->
            eventually { scenario.onActivity { assertEquals(2, it.notes("Unavailable. Tap to retry")) } }
            settles()
            assertEquals("a reopened screen asks again", 2, source.fetched.size)

            // A tap is the owner's own request, and clears it.
            source.fetchError = null
            scenario.onActivity { it.all(R.id.media_status).first { v -> (v as TextView).text.toString() == "Unavailable. Tap to retry" }.performClick() }
            eventually { assertEquals(3, source.fetched.size) }
            settles()
            assertEquals(3, source.fetched.size)
        }
    }

    /** A tapped download that waited for a place is not forgotten by a screen that is left. */
    @Test
    fun aWaitingTappedDownloadStartsOnceTheNextScreenOpens() {
        source.fetchGate = CountDownLatch(1)
        listOf("one", "two", "three").forEachIndexed { i, name -> deliver("f$i", 1000L + i, file.copy(name = "$name.pdf")) }
        val first = open()
        shows("one.pdf")
        for (name in listOf("one", "two", "three")) onView(inRow("$name.pdf", R.id.media_action)).perform(click())
        eventually { assertEquals(2, source.fetched.size) }
        first.close()

        // The two that run end with no screen to start the third.
        source.fetchGate!!.countDown()
        eventually { assertEquals(0, onMain { Fetches.running }) }
        settles()
        assertEquals(2, source.fetched.size)
        assertEquals(listOf(false), onMain { Fetches.jobs.values.map { it.started } })

        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, "Carol Example")).use {
            eventually { assertEquals(3, source.fetched.size) }
            settles()
            assertEquals(1, source.fetched.count { it == "f2" })
            assertEquals(3, source.fetched.size)
        }
    }

    private fun <T> onMain(read: () -> T): T {
        var value: T? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { value = read() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /** A stranger's message request is not opened for its photos. */
    @Test
    fun photosAndVoiceInARequestWaitForATap() {
        source.addChat("r1", "Stranger", request = true)
        source.deliver("r1", "p9", "", 1000, notify = false, media = photo)
        source.deliver("r1", "v9", "", 2000, notify = false, media = voice)
        useFake(engine, source)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("fake", "r1"), "Stranger")).use { scenario ->
            eventually { scenario.onActivity { assertEquals(2, it.all(R.id.media_action).count { v -> (v as Button).text == "Download" }) } }
            settles()
            assertEquals(emptyList<String>(), source.fetched.toList())

            scenario.onActivity { it.all(R.id.media_action).first().performClick() }
            eventually { assertEquals(1, source.fetched.size) }
            settles()
            assertEquals(1, source.fetched.size)

            // Accepted, it is a chat like the others.
            scenario.onActivity { it.findViewById<View>(R.id.accept).performClick() }
            eventually { assertEquals(setOf("p9", "v9"), source.fetched.toSet()) }
        }
    }

    @Test
    fun progressAndCancel() {
        source.fetchGate = CountDownLatch(1)
        source.fetchProgress = listOf(3L to 10L)
        deliver("v1", 1000, video)
        open().use { scenario ->
            shows("clip.mp4")
            onView(inRow("clip.mp4", R.id.media_action)).perform(click())
            eventually {
                scenario.onActivity {
                    val bar = it.all(R.id.media_progress).single() as ProgressBar
                    assertFalse(bar.isIndeterminate)
                    assertEquals(30, bar.progress * 100 / bar.max)
                }
            }
            onView(withId(R.id.media_cancel)).check(matches(isDisplayed())).perform(click())
            eventually { assertEquals(listOf("v1"), source.cancelled.toList()) }
            // Cancelled by its owner: no failure, no new request, and a tap starts it again.
            eventually { onView(inRow("clip.mp4", R.id.media_action)).check(matches(withText("Download"))) }
            onView(withText("Unavailable. Tap to retry")).check(notShown)
            settles()
            assertEquals(1, source.fetched.size)
        }
    }

    @Test
    fun progressWithoutATotalIsIndeterminate() {
        source.fetchGate = CountDownLatch(1)
        source.fetchProgress = listOf(3L to 0L)
        deliver("v1", 1000, video)
        open().use { scenario ->
            shows("clip.mp4")
            onView(inRow("clip.mp4", R.id.media_action)).perform(click())
            eventually {
                scenario.onActivity { assertTrue((it.all(R.id.media_progress).single() as ProgressBar).isIndeterminate) }
            }
            source.fetchGate!!.countDown()
        }
    }

    @Test
    fun automaticFetchesGoOneAtATimeAndATapUsesTheOtherPlace() {
        source.fetchGate = CountDownLatch(1)
        deliver("p1", 1000, photo)
        deliver("p2", 2000, photo)
        deliver("p3", 3000, photo)
        deliver("f1", 4000, file)
        deliver("f2", 5000, file.copy(name = "other.pdf"))
        open().use {
            eventually { assertEquals(1, source.fetched.size) }
            settles()
            assertEquals("one at a time, though two may run", 1, source.fetched.size)

            // The owner's tap does not wait for the photos.
            onView(inRow("report.pdf", R.id.media_action)).perform(click())
            eventually { assertEquals(2, source.fetched.size) }
            assertTrue("f1" in source.fetched)
            // The cap is still two for everything together.
            onView(inRow("other.pdf", R.id.media_action)).perform(click())
            settles()
            assertEquals(2, source.fetched.size)
            assertTrue("${source.mostFetching} at once", source.mostFetching <= 2)

            source.fetchGate!!.countDown()
            eventually { assertEquals(setOf("p1", "p2", "p3", "f1", "f2"), source.fetched.toSet()) }
            settles()
            assertEquals(5, source.fetched.size)
            assertTrue("${source.mostFetching} at once", source.mostFetching <= 2)
        }
    }

    @Test
    fun aDownloadThatOutlivesItsScreenDoesNotKeepTheScreenAlive() {
        source.fetchGate = CountDownLatch(1)
        deliver("f0", 1000L, file.copy(name = "one.pdf"))
        val screen = open()
        shows("one.pdf")
        onView(inRow("one.pdf", R.id.media_action)).perform(click())
        eventually { assertEquals(1, source.fetched.size) }
        screen.close()
        // The fetch goes on, and what it leaves in the process (the job, the rows slot) points at no screen.
        val pinned = onMain {
            Fetches.rows != null || Fetches.jobs.values.any { job ->
                generateSequence<Class<*>>(job.javaClass) { it.superclass }.flatMap { it.declaredFields.asSequence() }.any { f ->
                    f.isAccessible = true
                    val v = f.get(job)
                    v is android.app.Activity || v is MediaRows
                }
            }
        }
        assertFalse("a running download pins the closed screen", pinned)
        source.fetchGate!!.countDown()
        eventually { assertEquals(0, onMain { Fetches.running }) }
    }

    @Test
    fun atMostTwoTappedFetchesRunAtOnce() {
        source.fetchGate = CountDownLatch(1)
        listOf("one", "two", "three").forEachIndexed { i, name -> deliver("f$i", 1000L + i, file.copy(name = "$name.pdf")) }
        open().use {
            shows("one.pdf")
            for (name in listOf("one", "two", "three")) onView(inRow("$name.pdf", R.id.media_action)).perform(click())
            eventually { assertEquals(2, source.fetched.size) }
            settles()
            assertEquals(2, source.fetched.size)
            source.fetchGate!!.countDown()
            eventually { assertEquals(setOf("f0", "f1", "f2"), source.fetched.toSet()) }
            assertTrue("${source.mostFetching} at once", source.mostFetching <= 2)
        }
    }

    @Test
    fun failedSendHasRetryButton() {
        source.sendStatus = "failed"
        source.send("c1", "lost")
        source.sendStatus = "sent"
        source.retryGate = CountDownLatch(1)
        open().use { scenario ->
            shows("failed")
            onView(withId(R.id.retry)).check(matches(isDisplayed()))
            // Two taps in the same frame: nothing can have disabled the button between them.
            scenario.onActivity {
                val button = it.all(R.id.retry).single()
                button.performClick()
                button.performClick()
            }
            eventually { assertEquals(1, source.retried.size) }
            settles()
            assertEquals(1, source.retried.size)
            // Running: the button is off until it has answered.
            scenario.onActivity { assertFalse(it.all(R.id.retry).single().isEnabled) }
            source.retryGate!!.countDown()
            eventually { scenario.onActivity { assertEquals(0, it.all(R.id.retry).size) } }
            assertEquals(1, source.retried.size)
        }
    }

    private fun ThreadActivity.rowsSaying(text: String) = all(R.id.body).count { (it as TextView).text.toString() == text }

    @Test
    fun aRetriedMessageLeavesNoOldRow() {
        source.sendStatus = "failed"
        source.send("c1", "lost")
        source.sendStatus = "sent"
        open().use { scenario ->
            shows("failed")
            onView(withId(R.id.retry)).perform(click())
            eventually { assertEquals(1, source.retried.size) }
            // The resent message has a new ID, and the failed one is not left in front of it.
            eventually {
                scenario.onActivity {
                    assertEquals(1, it.rowsSaying("lost"))
                    assertEquals(0, it.all(R.id.retry).size)
                }
            }
        }
    }

    @Test
    fun aRetryThatKeepsTheIDHidesNothing() {
        source.sendStatus = "failed"
        source.send("c1", "lost")
        source.sendStatus = "sent"
        source.retryKeepsID = true
        open().use { scenario ->
            shows("failed")
            onView(withId(R.id.retry)).perform(click())
            eventually { assertEquals(1, source.retried.size) }
            eventually { scenario.onActivity { assertEquals(0, it.all(R.id.retry).size) } }
            settles()
            scenario.onActivity { assertEquals(1, it.rowsSaying("lost")) }
        }
    }

    @Test
    fun recreatingMidFetchKeepsTheLimitAndAsksOnce() {
        source.fetchGate = CountDownLatch(1)
        deliver("p1", 1000, photo)
        deliver("p2", 2000, photo)
        deliver("p3", 3000, photo)
        open().use { scenario ->
            eventually { assertEquals(1, source.fetched.size) }
            val running = source.fetched.toSet()
            scenario.recreate()
            // The old rows let go of what they were fetching.
            eventually { assertEquals(1, source.cancelCalls.size) }
            assertEquals(running, source.cancelCalls.toSet())
            settles()
            source.fetchGate!!.countDown()
            eventually { assertEquals(setOf("p1", "p2", "p3"), source.fetched.toSet()) }
            settles()
            assertTrue("${source.mostFetching} at once", source.mostFetching <= 1)
            assertFalse(source.fetchedTwiceAtOnce)
        }
    }

    @Test
    fun aTappedDownloadSurvivesRecreation() {
        source.fetchGate = CountDownLatch(1)
        deliver("v1", 1000, video)
        deliver("p1", 2000, photo)
        open().use { scenario ->
            shows("clip.mp4")
            onView(inRow("clip.mp4", R.id.media_action)).perform(click())
            eventually { assertTrue("v1" in source.fetched) }
            scenario.recreate()

            // The new screen shows it as running, and does not ask for it again or stop it.
            eventually { onView(inRow("clip.mp4", R.id.media_cancel)).check(matches(isDisplayed())) }
            settles()
            assertFalse("v1" in source.cancelCalls)
            assertEquals(1, source.fetched.count { it == "v1" })
            assertTrue("${source.mostFetching} at once", source.mostFetching <= 2)
            assertFalse(source.fetchedTwiceAtOnce)

            source.fetchGate!!.countDown()
            eventually { onView(inRow("clip.mp4", R.id.media_action)).check(matches(withText("Open"))) }
            assertEquals(1, source.fetched.count { it == "v1" })
            assertFalse("v1" in source.cancelCalls)
        }
    }

    @Test
    fun aVoiceMessageStopsWhenItScrollsAway() {
        val path = stored("hash-voice2", silence())
        deliver("v1", 1000, voice.copy(path = path, mime = "audio/wav"))
        repeat(60) { source.deliver("c1", "t$it", "line $it", 2000L + it, notify = false) }
        open().use { scenario ->
            scenario.onActivity { it.findViewById<ListView>(R.id.messages).setSelection(0) }
            eventually { onView(allOf(withId(R.id.media_action), isDisplayed())).check(matches(withText("Play"))) }
            onView(allOf(withId(R.id.media_action), isDisplayed())).perform(click())
            eventually { onView(allOf(withId(R.id.media_action), isDisplayed())).check(matches(withText("Stop"))) }
            eventually { scenario.onActivity { assertEquals(MessageRef("fake", "v1"), it.media.playing) } }

            // Scrolled so that the voice row is out of the window, whatever the height of the screen and the font.
            scenario.onActivity { it.findViewById<ListView>(R.id.messages).setSelectionFromTop(60, 0) }
            eventually { scenario.onActivity { assertTrue("the voice row is still on screen", it.findViewById<ListView>(R.id.messages).firstVisiblePosition > 0) } }
            eventually { scenario.onActivity { assertEquals(null, it.media.playing) } }
            scenario.onActivity { it.findViewById<ListView>(R.id.messages).setSelection(0) }
            eventually { onView(allOf(withId(R.id.media_action), isDisplayed())).check(matches(withText("Play"))) }
        }
    }

    private fun loneSurrogates(text: String) = text.codePoints().toArray().any { it < 0x10000 && Character.isSurrogate(it.toChar()) }

    @Test
    fun hostileNamesLoseTheirInvisibleCharacters() {
        val hostile = "a\u202Eexe.txt\u2028b\u2029c\u2066d\u200Be\u0007f"
        assertEquals("a exe.txt b c d e f", displayName(hostile))
        assertEquals("a_exe.txt_b_c_d_e_f", safeFileName(hostile))

        // A cut never splits a pair, and a long name keeps its extension.
        val emoji = "\uD83D\uDE00"
        assertEquals(300, displayName(emoji.repeat(200)).length)
        assertEquals(299, displayName("a" + emoji.repeat(200)).length)
        assertFalse(loneSurrogates(displayName("a" + emoji.repeat(200))))
        val cut = safeFileName(emoji.repeat(60) + ".jpeg")
        assertFalse(loneSurrogates(cut))
        assertTrue(cut, cut.endsWith(".jpeg") && cut.length <= 100)
        val long = safeFileName("x".repeat(300) + ".mp4")
        assertEquals(100, long.length)
        assertTrue(long.endsWith(".mp4"))
    }

    @Test
    fun aSentMessageHasNoRetryButton() {
        source.send("c1", "fine")
        open().use {
            shows("fine")
            onView(withId(R.id.retry)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        }
    }

    @Test
    fun longOrEmptyNameIsOneLine() {
        val long = "../../" + "x".repeat(400) + ".pdf"
        deliver("f1", 1000, file.copy(name = long))
        deliver("f2", 2000, file.copy(name = ""))
        deliver("f3", 3000, file.copy(name = "a/b/c.txt"))
        deliver("f4", 4000, file.copy(name = "line one\nline two"))
        open().use { scenario ->
            shows("File")
            shows("a/b/c.txt")
            eventually {
                scenario.onActivity {
                    val names = it.all(R.id.media_name).map { name -> name as TextView }
                    assertEquals(4, names.size)
                    for (name in names) {
                        assertEquals(name.text.toString(), 1, name.layout.lineCount)
                    }
                    val shown = names.first { name -> name.text.startsWith("../../") }
                    assertTrue(shown.layout.getEllipsisCount(0) > 0)
                    assertFalse(names.any { name -> name.text.contains('\n') })
                }
            }
            settles()
            assertEquals(emptyList<String>(), source.fetched.toList())
        }
        assertEquals("File", displayName(""))
        assertEquals("File", displayName("   "))
        assertEquals(300, displayName("y".repeat(900)).length)
        assertFalse(safeFileName("../../etc/passwd").contains('/'))
        assertFalse(safeFileName("../../etc/passwd").startsWith("."))
        assertEquals("File", safeFileName(""))
        assertEquals("File", safeFileName(".."))
    }

    @Test
    fun saveAndShareOnlyOnTap() {
        val path = stored("hash-notes", "notes".toByteArray())
        deliver("f1", 1000, Media(MediaKind.FILE, "notes.txt", "text/plain", 5, path))
        deliver("f2", 2000, file)

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = File(context.cacheDir, "saved.txt").also { made += it; it.delete() }
        open().use {
            shows("notes.txt")
            shows("report.pdf")
            // Added once the screen is up: a monitor present at the launch stops the launch.
            val saveFilter = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("text/plain")
            }
            val saved = instrumentation.addMonitor(
                saveFilter,
                Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target))),
                true,
            )
            val shared = instrumentation.addMonitor(
                IntentFilter(Intent.ACTION_CHOOSER),
                Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
                true,
            )
            try {
                // Only a file that is here can be saved or shared.
                onView(inRow("notes.txt", R.id.media_save)).check(matches(isDisplayed()))
                onView(inRow("notes.txt", R.id.media_share)).check(matches(isDisplayed()))
                onView(inRow("report.pdf", R.id.media_save)).check(matches(withEffectiveVisibility(Visibility.GONE)))
                onView(inRow("report.pdf", R.id.media_share)).check(matches(withEffectiveVisibility(Visibility.GONE)))
                settles()
                assertEquals(0, saved.hits)
                assertEquals(0, shared.hits)
                assertFalse(target.exists())

                onView(inRow("notes.txt", R.id.media_share)).perform(click())
                eventually { assertEquals(1, shared.hits) }
                assertEquals(0, saved.hits)

                onView(inRow("notes.txt", R.id.media_save)).perform(click())
                eventually { assertEquals(1, saved.hits) }
                eventually { assertEquals("notes", target.readText()) }
            } finally {
                instrumentation.removeMonitor(saved)
                instrumentation.removeMonitor(shared)
            }
        }
    }

    @Test
    fun aPresentPhotoIsDecodedAtViewSize() {
        val big = Bitmap.createBitmap(3000, 2000, Bitmap.Config.RGB_565)
        val bytes = java.io.ByteArrayOutputStream().also { big.compress(Bitmap.CompressFormat.JPEG, 50, it) }.toByteArray()
        val path = stored("hash-photo", bytes)
        deliver("p1", 1000, photo.copy(path = path, width = 3000, height = 2000))
        open().use { scenario ->
            eventually {
                scenario.onActivity {
                    val image = it.all(R.id.photo).single() as ImageView
                    val shown = (image.drawable as android.graphics.drawable.BitmapDrawable).bitmap
                    assertTrue("${shown.width}", shown.width in 1 until 3000)
                }
            }
            assertEquals(emptyList<String>(), source.fetched.toList())
        }
    }

    @Test
    fun aVoiceMessageCanBePlayedAndStopped() {
        val path = stored("hash-voice", silence())
        deliver("v1", 1000, voice.copy(path = path, mime = "audio/wav"))
        open().use {
            eventually { onView(withId(R.id.media_action)).check(matches(withText("Play"))) }
            onView(withId(R.id.media_action)).perform(click())
            eventually { onView(withId(R.id.media_action)).check(matches(withText("Stop"))) }
            onView(withId(R.id.media_action)).perform(click())
            eventually { onView(withId(R.id.media_action)).check(matches(withText("Play"))) }
            assertEquals(emptyList<String>(), source.fetched.toList())
        }
    }

    /** Eight seconds of silence as a WAV file. */
    private fun silence(): ByteArray {
        val data = ByteArray(8000 * 2 * 8)
        fun le(value: Int, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
        return "RIFF".toByteArray() + le(36 + data.size, 4) + "WAVEfmt ".toByteArray() + le(16, 4) + le(1, 2) + le(1, 2) +
            le(8000, 4) + le(16000, 4) + le(2, 2) + le(16, 2) + "data".toByteArray() + le(data.size, 4) + data
    }

    @Test
    fun filesOnScreenCountAsUsedOnceAndWithoutARequest() {
        val path = stored("hash-seen", "notes".toByteArray())
        deliver("f1", 1000, Media(MediaKind.FILE, "seen.txt", "text/plain", 5, path))
        deliver("f2", 2000, file) // not downloaded: nothing to touch
        open().use {
            shows("seen.txt")
            shows("report.pdf")
            val deadline = SystemClock.uptimeMillis() + 5000
            while (synchronized(source) { source.touched.isEmpty() } && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
            // A barrier, not a wait: what the engine and the main thread were given has run, so a second touch would be in.
            engineIdle()
            assertEquals(listOf("f1"), synchronized(source) { source.touched.toList() })
            assertTrue(synchronized(source) { source.fetched.isEmpty() })
        }
    }
}
