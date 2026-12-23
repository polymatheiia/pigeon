package dev.polymatheiia.pigeon

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A hint disappears when the owner types: every field also has a label that stays, and says what it is for. */
class FieldLabelsTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()

    @Before fun start() {
        useFake(fake)
        // The backup screen shows a running or finished note by what an earlier test left.
        BackupWork.reset()
    }
    @After fun stop() { NewChat.reset(); Engine.reset() }

    private fun views(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    /** The text of the label of [field], which must be a TextView that names it. */
    private fun labelOf(root: View, field: Int): String? =
        views(root).filterIsInstance<TextView>().firstOrNull { it.labelFor == field && it !is android.widget.EditText }?.text?.toString()

    @Test
    fun theFieldsOfTheLayoutsHaveLabels() {
        val root = View.inflate(android.view.ContextThemeWrapper(context, R.style.App), R.layout.telegram_login, null)
        for (field in listOf(R.id.tg_phone, R.id.tg_code, R.id.tg_password)) assertTrue("telegram_login $field", !labelOf(root, field).isNullOrBlank())
    }

    @Test
    fun theNewChatFieldsHaveLabels() {
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val root = activity.findViewById<View>(android.R.id.content)
                assertEquals("Group name", labelOf(root, R.id.group_name))
                assertEquals("Search for a person", labelOf(root, R.id.query))
            }
        }
    }

    private fun asksForNoLearning(field: android.widget.EditText) =
        field.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0

    /** What is typed here must not end up in the keyboard's dictionary, which may be synced. */
    @Test
    fun everyFieldAsksTheKeyboardNotToLearn() {
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                for (layout in listOf(R.layout.telegram_login, R.layout.chat_list, R.layout.new_chat, R.layout.thread)) {
                    val fields = views(activity.layoutInflater.inflate(layout, null)).filterIsInstance<android.widget.EditText>()
                    assertTrue("no field in ${context.resources.getResourceEntryName(layout)}", fields.isNotEmpty())
                    for (field in fields) assertTrue(context.resources.getResourceEntryName(field.id), asksForNoLearning(field))
                }
                // Made in code, as the dialogs and the forms make theirs.
                assertTrue(asksForNoLearning(android.widget.EditText(activity).apply { setSingleLine() }))
            }
        }
    }

    @Test
    fun theLabelOfATelegramFieldShowsWithTheField() {
        val root = View.inflate(android.view.ContextThemeWrapper(context, R.style.App), R.layout.telegram_login, null)
        // Hidden together: a label with no field under it would be noise.
        for (field in listOf(R.id.tg_phone, R.id.tg_code, R.id.tg_password)) {
            val label = views(root).filterIsInstance<TextView>().first { it.labelFor == field }
            assertEquals(root.findViewById<View>(field).visibility, label.visibility)
        }
    }

    @Test
    fun theFolderNameHasALabel() {
        ActivityScenario.launch(FolderEditorActivity::class.java).use {
            // The form is lost if the screen is made again (a configuration change that a test before left in flight): open it again.
            eventually {
                if (runCatching { onView(withId(R.id.folder_name)).check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }.isFailure) {
                    onView(withId(R.id.folder_new)).perform(click())
                }
                var label: String? = null
                onView(withId(R.id.folder_name)).perform(inspect { v -> label = labelOf(v.rootView, v.id) })
                assertEquals("Name", label)
            }
        }
    }

    /** A description on a text field would be read instead of what was typed. */
    @Test
    fun aSettingsFieldIsNamedByItsHintAndNotByADescription() {
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val hex = activity.findViewById<android.widget.EditText>(R.id.settings_accent_hex)
                assertTrue(hex.hint.isNotEmpty())
                assertEquals(null, hex.contentDescription)
            }
        }
    }

    @Test
    fun theBackupPassphraseHasALabel() {
        ActivityScenario.launch(BackupActivity::class.java).use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val root = activity.findViewById<View>(android.R.id.content)
                    assertEquals("Passphrase", labelOf(root, R.id.backup_pass))
                    assertEquals("Passphrase again", labelOf(root, R.id.backup_pass2))
                }
            }
        }
    }

    private fun inspect(block: (View) -> Unit) = object : androidx.test.espresso.ViewAction {
        override fun getConstraints() = org.hamcrest.Matchers.any(View::class.java)
        override fun getDescription() = "inspect"
        override fun perform(uiController: androidx.test.espresso.UiController, view: View) = block(view)
    }
}
