package dev.quemachine.unifiedmessenger

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ShareTest {
    @get:Rule val permission = notifications()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val engine = FakeEngineApi()
    private val source = FakeSource().apply {
        addChat("c1", "Carol Example")
        addChat("c2", "Dave Example")
    }
    private val made = mutableListOf<File>()

    @After
    fun cleanUp() {
        made.forEach { it.delete() }
        captures().forEach { it.delete() }
    }

    /** What is waiting in the capture directory, where the copies of what is being sent are kept. */
    private fun captures(): List<File> =
        File(context.filesDir, "engine/media/capture").listFiles().orEmpty().toList()

    /** A file that another app's provider hands out. A null content makes the file one that is not there. */
    private fun shared(name: String, content: ByteArray?): Uri {
        val dir = File(context.filesDir, "engine/media/shared").apply { mkdirs() }
        val file = File(dir, "in-${made.size}-${System.nanoTime()}")
        if (content != null) file.writeBytes(content)
        made += file
        return FileProvider.getUriForFile(context, "${context.packageName}.share-fixtures", file, name)
    }

    private fun sharing(vararg uris: Uri): Intent =
        (if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList())))
            .setType("*/*").setClass(context, ShareActivity::class.java)

    private fun sharingText(text: String): Intent =
        Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            .setClass(context, ShareActivity::class.java)

    private fun open(intent: Intent): ActivityScenario<ShareActivity> {
        useFake(engine, source)
        return ActivityScenario.launch(intent)
    }

    private fun choose(name: String) {
        shows(name)
        onView(withText(name)).perform(click())
    }

    private fun confirm() {
        eventually { onView(withText("Send")).inRoot(isDialog()).perform(click()) }
    }

    private fun shownError(scenario: ActivityScenario<ShareActivity>): String {
        var text = ""
        scenario.onActivity { text = it.findViewById<TextView>(R.id.error).run { if (visibility == View.VISIBLE) this.text.toString() else "" } }
        return text
    }

    private fun settles() = SystemClock.sleep(700)

    @Test
    fun shareAsksChatThenConfirms() {
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            // The content is copied before any chat is picked.
            eventually { assertEquals(1, captures().size) }
            choose("Carol Example")
            // The dialog names the chat, and nothing is sent until it is answered.
            eventually { onView(withText("Send to Carol Example?")).inRoot(isDialog()).check(matches(isDisplayed())) }
            settles()
            assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
            assertEquals(emptyList<Pair<String, String>>(), source.sent)

            confirm()
            eventually { assertEquals(1, source.sentFiles.size) }
            val sent = source.sentFiles.single()
            assertEquals("c1", sent.chatID)
            assertEquals(MediaKind.FILE, sent.kind)
            assertEquals("notes.txt", sent.name)
            // The copy is gone once the call has returned, and the screen with it.
            eventually { assertEquals(emptyList<File>(), captures()) }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
        }
    }

    @Test
    fun cancelSendsNothing() {
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            eventually { assertEquals(1, captures().size) }
            choose("Dave Example")
            eventually { onView(withText("Send to Dave Example?")).inRoot(isDialog()).check(matches(isDisplayed())) }
            onView(withText("Cancel")).inRoot(isDialog()).perform(click())

            eventually { assertEquals(emptyList<File>(), captures()) }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
            settles()
            assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
        }
    }

    @Test
    fun recreateDoesNotSendAgain() {
        val gate = CountDownLatch(1)
        source.sendGate = gate
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            choose("Carol Example")
            confirm()
            eventually { assertEquals(1, source.sentFiles.size) }

            // Turned over while the upload runs: the new screen does not take the share up again.
            scenario.recreate()
            settles()
            onView(withText("Carol Example")).check(doesNotExist())
            assertEquals(1, captures().size)
            assertEquals(1, source.sentFiles.size)

            gate.countDown()
            eventually { assertEquals(emptyList<File>(), captures()) }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
            settles()
            assertEquals(1, source.sentFiles.size)
        }
    }

    @Test
    fun recreateAfterAFailedSendDoesNotOfferItAgain() {
        source.sendError = "network down"
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            choose("Carol Example")
            confirm()
            eventually { assertTrue(shownError(scenario), shownError(scenario).contains("network down")) }

            scenario.recreate()
            eventually { assertTrue(shownError(scenario).contains("network down")) }
            onView(withText("Carol Example")).check(doesNotExist())
            settles()
            // Nothing was tried again, and nothing is left behind.
            assertEquals(1, source.sentFiles.size)
            assertEquals(emptyList<File>(), captures())
        }
    }

    @Test
    fun doubleConfirmSendsOnce() {
        val gate = CountDownLatch(1)
        source.sendGate = gate
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            eventually { assertTrue(captures().isNotEmpty()) }
            shows("Carol Example")
            // Two taps in one frame, before the screen has changed.
            scenario.onActivity { activity ->
                val chat = Chat(ChatKey("fake", "c1"), "Carol Example", "", 0)
                activity.sendTo(chat)
                activity.sendTo(chat)
            }
            eventually { assertEquals(1, source.sentFiles.size) }
            settles()
            gate.countDown()
            settles()
            assertEquals(1, source.sentFiles.size)
        }
    }

    @Test
    fun relaunchFromRecentsIsIgnored() {
        useFake(engine, source)
        // A copy that something else is using must stay where it is.
        val inUse = Captures.create(context).apply { writeText("in use") }
        val monitor = instrumentation.addMonitor(ShareActivity::class.java.name, null, false)
        try {
            context.startActivity(
                sharing(shared("notes.txt", "some notes".toByteArray()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY),
            )
            val activity = monitor.waitForActivityWithTimeout(10_000)!!
            eventually { assertTrue(activity.isFinishing || activity.isDestroyed) }
            settles()
            assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
            // No copy was made and the one in use was not touched.
            assertEquals(listOf(inUse.path), captures().map { it.path })
            assertTrue(inUse.exists())
        } finally {
            instrumentation.removeMonitor(monitor)
            Captures.drop(inUse)
        }
    }

    @Test
    fun unreadableUriShowsError() {
        // A file that is not there.
        open(sharing(shared("gone.txt", null))).use { scenario ->
            eventually { assertEquals("This file cannot be read", shownError(scenario)) }
            onView(withText("Carol Example")).check(doesNotExist())
        }
        // A file with nothing in it.
        open(sharing(shared("empty.txt", ByteArray(0)))).use { scenario ->
            eventually { assertEquals("This file is empty", shownError(scenario)) }
        }
        // The first of two that can be read does not stay behind when the second cannot.
        open(sharing(shared("a.txt", "a".toByteArray()), shared("b.txt", null))).use { scenario ->
            eventually { assertEquals("This file cannot be read", shownError(scenario)) }
            onView(withText("Carol Example")).check(doesNotExist())
        }
        // What another app names that is ours is no share.
        val ours = FileProvider.getUriForFile(
            context, "${context.packageName}.media",
            File(context.filesDir, "engine/media/own").apply { parentFile!!.mkdirs(); writeText("own"); made += this },
        )
        open(sharing(ours)).use { scenario ->
            eventually { assertEquals("This file cannot be read", shownError(scenario)) }
        }
        settles()
        assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
        assertEquals(emptyList<File>(), captures())
    }

    @Test
    fun textShareSendsText() {
        open(sharingText("hello from another app")).use { scenario ->
            choose("Carol Example")
            eventually { onView(withText("Send to Carol Example?")).inRoot(isDialog()).check(matches(isDisplayed())) }
            settles()
            assertEquals(emptyList<Pair<String, String>>(), source.sent)

            confirm()
            eventually { assertEquals(listOf("c1" to "hello from another app"), source.sent) }
            assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
        }
    }

    @Test
    fun severalItemsGoInOrderAndStopAtTheFirstFailure() {
        source.whileSending = { if (source.sentFiles.size == 2) source.sendError = "network down" }
        val uris = listOf("1.txt", "2.txt", "3.txt", "4.txt").map { shared(it, it.toByteArray()) }
        open(sharing(*uris.toTypedArray())).use { scenario ->
            choose("Carol Example")
            confirm()
            eventually { assertTrue(shownError(scenario).contains("network down")) }
            settles()
            // The third failed; the fourth was not tried.
            assertEquals(listOf("1.txt", "2.txt", "3.txt"), source.sentFiles.map { it.name })
            val said = shownError(scenario)
            assertTrue(said, said.contains("Sent 2 of 4"))
            assertTrue(said, said.contains("3.txt"))
            assertEquals(emptyList<File>(), captures())
        }
    }

    @Test
    fun tooManyItemsSendsNothing() {
        val uris = (1..11).map { shared("$it.txt", "x".toByteArray()) }
        open(sharing(*uris.toTypedArray())).use { scenario ->
            eventually { assertTrue(shownError(scenario), shownError(scenario).contains("at most 10")) }
            onView(withText("Carol Example")).check(doesNotExist())
            assertEquals(emptyList<File>(), captures())
            assertEquals(emptyList<FakeSource.SentFile>(), source.sentFiles)
        }
    }

    // The app has no lock of its own, so there is no lock for the share screen to show first.
    // What stops a send everywhere is a stopped network, and the share screen obeys that.
    @Test
    fun stoppedNetworkSendsNothing() {
        engine.addChat("m1", "Bob Messenger")
        engine.haltedCode = "checkpoint"
        open(sharing(shared("notes.txt", "some notes".toByteArray()))).use { scenario ->
            shows("Stopped: checkpoint. Nothing more is sent to Messenger.")
            choose("Bob Messenger")
            eventually { assertTrue(shownError(scenario).contains("checkpoint")) }
            settles()
            onView(withText("Send to Bob Messenger?")).check(doesNotExist())
            assertEquals(emptyList<String>(), engine.sent)
            assertEquals(0, engine.sentFiles.size)
        }
    }
}
