package dev.polymatheiia.pigeon

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A line of the app's own in a thread, such as "the encryption key of Bob changed". */
class NoticeTest {
    @get:Rule val permission = notifications()

    private val words = "The encryption key of Bob changed."
    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        pageSize = 50
        addChat("c1", "Bob Example", isGroup = true)
        add("c1", "m1", "hello", now - 30_000)
        add("c1", "k", words, now - 20_000, notice = "key-changed")
        add("c1", "m2", "new phone", now - 10_000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun line(id: String, notice: String = "") = Message(id, if (notice == "") "Bob" else "", id, "", now, false, notice = notice)

    @Test
    fun theEngineSaysThatALineIsANotice() {
        val json = """[
            {"id":"a","senderName":"","body":"x","status":"","timestampMS":1,"fromMe":false,"notice":"key-changed"},
            {"id":"b","senderName":"Bob","body":"hi","status":"","timestampMS":2,"fromMe":false}]"""
        assertEquals(listOf("key-changed", ""), parseMessages(json).map { it.notice })
    }

    @Test
    fun aNoticeJoinsNoRunAndHasNoSender() {
        val rows = ThreadRows.build(listOf(line("a"), line("k", "key-changed"), line("l", "key-changed"), line("b")), now)
        assertTrue(rows.none { it.joinedAbove || it.joinedBelow })
        assertEquals(listOf(true, false, false, true), rows.map { it.showSender })
    }

    @Test
    fun aNoticeCanOnlyBeCopied() {
        assertEquals(listOf(MessageActions.Item.COPY), MessageActions.items(line("k", "key-changed")))
    }

    @Test
    fun aNoticeIsNotTheNewestThatCameIn() {
        fake.add("c1", "k2", words, now, notice = "key-changed")
        val key = ChatKey("messenger", "c1")
        assertEquals("m2", ChatThread(listOf(key)).newestIncoming(Engine.inbox(fake), key))
    }

    @Test
    fun aNoticeStandsInTheMiddleWithoutTimeOrSender() {
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use { screen ->
            fun row(text: String, check: (View) -> Unit) = eventually {
                screen.onActivity { activity ->
                    val list = activity.findViewById<ListView>(R.id.messages)
                    val row = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.findViewById<TextView>(R.id.body).text.toString() == text }
                    checkNotNull(row) { "no row for $text" }
                    check(row)
                }
            }
            fun shown(row: View, id: Int) = row.findViewById<View>(id).visibility == View.VISIBLE
            fun gravity(row: View) = (row.findViewById<View>(R.id.bubble).layoutParams as LinearLayout.LayoutParams).gravity
            row(words) {
                assertEquals(Gravity.CENTER_HORIZONTAL, gravity(it))
                assertFalse("no time", shown(it, R.id.meta))
                assertFalse("no sender", shown(it, R.id.sender))
                val bubble = it.findViewById<View>(R.id.bubble)
                assertEquals("in the middle", it.width / 2f, bubble.left + bubble.width / 2f, 1f)
            }
            row("new phone") {
                assertEquals(Gravity.START, gravity(it))
                assertTrue(shown(it, R.id.meta))
                assertTrue(shown(it, R.id.sender))
            }
        }
    }
}
