package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Every menu and dialog of the app is centred: its title, its words, its rows and its buttons, as the message menu is. */
class CentredMenusTest {
    @get:Rule val permission = notifications()

    @Before fun start() {
        AppSettings(context).clear()
        useFake(FakeEngineApi())
    }

    @After fun stop() {
        AppSettings(context).clear()
        CallTargets.installed = CallTargets.defaultInstalled
        Engine.reset()
    }

    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()

    /** The words of [view] are drawn around the middle of [view], whatever stands beside them. */
    private fun assertCentred(view: TextView) {
        val layout = view.layout
        for (line in 0 until layout.lineCount) {
            val middle = view.totalPaddingLeft + (layout.getLineLeft(line) + layout.getLineRight(line)) / 2 - view.scrollX
            assertEquals("\"${view.text}\" in ${view.width} px", view.width / 2f, middle, 3f)
        }
    }

    /** The middle of [view] is the middle of the window it is in. */
    private fun assertInTheMiddle(view: View) {
        val at = IntArray(2).also(view::getLocationInWindow)
        assertEquals("${(view as? TextView)?.text}", view.rootView.width / 2f, at[0] + view.width / 2f, 3f)
    }

    private fun onDialog(build: (ThemedActivity) -> AlertDialog, check: (AlertDialog) -> Unit) {
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            var dialog: AlertDialog? = null
            screen.onActivity { dialog = build(it) }
            eventually {
                screen.onActivity {
                    assertTrue(dialog!!.window!!.decorView.width > 0)
                    check(dialog!!)
                }
            }
            screen.onActivity { dialog?.dismiss() }
        }
    }

    private fun title(dialog: AlertDialog) = views(dialog.window!!.decorView).filterIsInstance<TextView>().first { it.text.toString() == "A title" }

    @Test
    fun theRowsAndTheTitleOfAMenu() = onDialog({ AlertDialog.Builder(it).setTitle("A title").setItems(arrayOf("Pin", "Add to folder"), null).showThemed() }) { dialog ->
        assertCentred(title(dialog))
        assertEquals(2, dialog.listView.childCount)
        for (i in 0 until 2) assertCentred(dialog.listView.getChildAt(i) as TextView)
    }

    @Test
    fun theRowsOfAListWithCheckBoxes() = onDialog({
        AlertDialog.Builder(it).setTitle("A title").setMultiChoiceItems(arrayOf("Work", "Family"), booleanArrayOf(true, false), null).setPositiveButton("Done", null).showThemed()
    }) { dialog ->
        assertEquals(2, dialog.listView.childCount)
        for (i in 0 until 2) assertCentred(dialog.listView.getChildAt(i) as TextView)
        assertInTheMiddle(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
    }

    @Test
    fun theWordsAndTheButtonsOfAQuestion() = onDialog({
        AlertDialog.Builder(it).setTitle("A title").setMessage("Unsend this message?").setNegativeButton("No", null).setPositiveButton("Yes", null).showThemed()
    }) { dialog ->
        assertCentred(dialog.findViewById(android.R.id.message))
        val no: Button = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        val yes: Button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val at = IntArray(2).also(no::getLocationInWindow)[0] to IntArray(2).also(yes::getLocationInWindow)[0] + yes.width
        assertEquals("the two buttons as one", no.rootView.width / 2f, (at.first + at.second) / 2f, 3f)
    }

    /** Two answers read as one word ("CancelLog out") when only the room inside the buttons parts them. */
    @Test
    fun theButtonsStandApartAtAnyTextSize() {
        try {
            for (scale in listOf("1.0", "2.0")) {
                putSetting("system", "font_scale", scale)
                for (answer in listOf("Log out", "Log out and remove everything")) onDialog({
                    AlertDialog.Builder(it).setMessage("Log out?").setNegativeButton("Cancel", null).setPositiveButton(answer, null).showThemed()
                }) { dialog ->
                    val no: Button = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                    val yes: Button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    assertTrue("$scale: laid out", no.width > 0 && yes.width > 0)
                    val (noAt, yesAt) = listOf(no, yes).map { IntArray(2).also(it::getLocationInWindow) }
                    val gap = yesAt[0] - noAt[0] - no.width
                    assertTrue("$scale, $answer: $gap px apart", gap >= no.resources.getDimensionPixelSize(R.dimen.space_l) - 1)
                }
            }
        } finally {
            putSetting("system", "font_scale", "1.0")
        }
    }

    @Test
    fun theNetworksToCallOn() {
        CallTargets.installed = { _, _ -> true }
        val labels = mapOf("telegram" to "Telegram", "whatsapp" to "WhatsApp")
        val chats = listOf(
            FakeSource("telegram", "Telegram").apply { addChat("77", "Anna") }.chats().single(),
            FakeSource("whatsapp", "WhatsApp").apply { addChat("w1", "Anna", phone = "+48 600 100 200") }.chats().single(),
        )
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            screen.onActivity { ThreadCallMenu(it, 1, { chats }, { labels }, {}).press() }
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.call_options))
                .inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog())
                .check { list, missing ->
                    if (missing != null) throw missing
                    list as android.widget.ListView
                    assertEquals(2, list.childCount)
                    for (i in 0 until 2) assertCentred(list.getChildAt(i) as TextView)
                    assertInTheMiddle(views(list.rootView).filterIsInstance<CheckBox>().single())
                }
        }
    }

    @Test
    fun theFolderButtonsHaveTheCornersOfTheOthers() {
        useFake(FakeEngineApi().apply { createFolder("Work", "", FolderRules()) })
        ActivityScenario.launch(FolderEditorActivity::class.java).use { screen ->
            shows("Work")
            screen.onActivity { activity ->
                val buttons = views(activity.window.decorView).filterIsInstance<Button>()
                assertTrue("${buttons.map { it.text }}", buttons.size >= 3)
                for (button in buttons) {
                    val shape = button.background as android.graphics.drawable.GradientDrawable
                    assertEquals("${button.text}", activity.resources.getDimension(R.dimen.radius_m), shape.cornerRadius, 0.5f)
                }
            }
        }
    }
}
