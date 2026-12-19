package dev.quemachine.unifiedmessenger

import android.view.View
import android.widget.ImageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A picture that only repeats the name beside it says nothing: a screen reader skips it instead of saying "Profile picture" on every row. */
class AvatarSilenceTest {
    private fun inflate(layout: Int) = View.inflate(context, layout, null)

    @Test
    fun theAvatarsInRowsAreLeftOutOfWhatIsSpoken() {
        val ids = mapOf(R.layout.chat_row to listOf(R.id.picture), R.layout.suggestion_row to listOf(R.id.picture_a, R.id.picture_b))
        for ((layout, pictures) in ids) for (id in pictures) {
            val view = inflate(layout).findViewById<ImageView>(id)
            assertNull("$id has no description", view.contentDescription)
            assertEquals("$id is not important", View.IMPORTANT_FOR_ACCESSIBILITY_NO, view.importantForAccessibility)
        }
    }
}

/** A long press is told to a screen reader by name: it is an action of the row (and of Send) it can pick. */
class LongPressNamedTest {
    @get:org.junit.Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @org.junit.Before fun start() { useFake(fake) }
    @org.junit.After fun stop() { Engine.reset() }

    private fun labels(view: View) = view.createAccessibilityNodeInfo().actionList.map { it.label?.toString() }

    @Test
    fun aChatRowAMessageAndSendNameWhatALongPressDoes() {
        androidx.test.core.app.ActivityScenario.launch(ChatListActivity::class.java).use { screen ->
            shows("Bob Example")
            var row: View? = null
            screen.onActivity { row = it.findViewById<android.widget.ListView>(R.id.chats).getChildAt(0) }
            org.junit.Assert.assertTrue(labels(row!!).toString(), "Pin, snooze, folders and more" in labels(row!!))
        }
        androidx.test.core.app.ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use { screen ->
            shows("hello there")
            var message: View? = null
            var send: View? = null
            screen.onActivity {
                message = it.findViewById<android.widget.ListView>(R.id.messages).getChildAt(0)
                send = it.findViewById(R.id.send)
            }
            org.junit.Assert.assertTrue(labels(message!!).toString(), "React, reply, copy and more" in labels(message!!))
            org.junit.Assert.assertTrue(labels(send!!).toString(), "Send at a chosen time" in labels(send!!))
        }
    }
}
