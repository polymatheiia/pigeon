package dev.quemachine.unifiedmessenger

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class FolderNamesTest {
    private fun folder(id: Long, name: String) = Folder(id, name, "", 0, FolderRules(), 0, 0, 0)

    @Test
    fun aNameNeedsWordsAndIsNotAllAndIsNotTakenAlready() {
        val have = listOf(folder(1, "Work"), folder(2, "Family"))
        assertNull(FolderNames.problem("Friends", have, 0))
        assertEquals("Give the folder a name.", FolderNames.problem("   ", have, 0))
        assertEquals("\"All\" is the first tab already. Pick another name.", FolderNames.problem(" all ", have, 0))
        assertEquals("Another folder has that name.", FolderNames.problem("WORK", have, 0))
        assertNull("its own name is fine when it is edited", FolderNames.problem("work", have, 1))
        assertNull("All of us is not All", FolderNames.problem("All of us", have, 0))
    }
}

class FolderEditorTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun order() = parseFolders(fake.folders()).map { it.name }

    private fun editor() = launch<FolderEditorActivity>()

    private fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    @Test
    fun allIsShownFirstAndHasNoButtons() {
        fake.createFolder("Work", "", FolderRules())
        editor().use {
            shows("All")
            shows("Work")
            onView(withContentDescription("Delete All")).check(doesNotExist())
            onView(withContentDescription("Edit All")).check(doesNotExist())
            shows("First tab, always there.")
        }
    }

    @Test
    fun foldersMoveUpAndDownWithButtonsAndTheEndsAreDisabled() {
        fake.createFolder("Work", "", FolderRules())
        fake.createFolder("Family", "", FolderRules())
        fake.createFolder("Misc", "", FolderRules())
        editor().use {
            shows("Family")
            onView(withContentDescription("Move Work up")).check(matches(not(isEnabled())))
            onView(withContentDescription("Move Misc down")).check(matches(not(isEnabled())))
            onView(withContentDescription("Move Family up")).perform(click())
            eventually { assertEquals(listOf("Family", "Work", "Misc"), order()) }
            onView(withContentDescription("Move Work down")).perform(click())
            eventually { assertEquals(listOf("Family", "Misc", "Work"), order()) }
            eventually { onView(withContentDescription("Move Work down")).check(matches(not(isEnabled()))) }
        }
    }

    @Test
    fun aNewFolderTakesAnIconAndRefusesAllAndABlankAndATakenName() {
        fake.createFolder("Work", "", FolderRules())
        editor().use {
            shows("Work")
            onView(withId(R.id.folder_new)).perform(click())
            onView(withId(R.id.folder_name)).perform(replaceText("All"))
            onView(withText("Save")).perform(click())
            shows("\"All\" is the first tab already. Pick another name.")
            onView(withId(R.id.folder_name)).perform(replaceText("work"))
            onView(withText("Save")).perform(click())
            shows("Another folder has that name.")
            onView(withId(R.id.folder_name)).perform(replaceText(" "))
            onView(withText("Save")).perform(click())
            shows("Give the folder a name.")
            assertEquals(listOf("Work"), order())

            onView(withId(R.id.folder_name)).perform(replaceText("Friends"))
            onView(withContentDescription("Star")).perform(click())
            onView(withText("Save")).perform(click())
            eventually { assertEquals(listOf("Work", "Friends"), order()) }
            assertEquals("star", parseFolders(fake.folders()).last().icon)
            shows("Friends")
        }
    }

    @Test
    fun theEngineRefusingANameIsSaidInTheFormToo() {
        editor().use {
            onView(withId(R.id.folder_new)).perform(click())
            onView(withId(R.id.folder_name)).perform(replaceText("Fine"))
            fake.createFolder("Fine", "", FolderRules())
            onView(withText("Save")).perform(click())
            shows("Another folder has that name.")
        }
    }

    @Test
    fun aFolderIsRenamedAndGetsAnotherIcon() {
        val id = fake.createFolder("Work", "star", FolderRules())
        editor().use {
            shows("Work")
            onView(withContentDescription("Edit Work")).perform(click())
            onView(withId(R.id.folder_name)).check(matches(withText("Work")))
            onView(withContentDescription("Heart")).perform(click())
            onView(withId(R.id.folder_name)).perform(replaceText("Office"))
            onView(withText("Save")).perform(click())
            eventually { assertEquals(listOf("Office"), order()) }
            assertEquals("heart", parseFolders(fake.folders()).single { it.id == id }.icon)
        }
    }

    @Test
    fun deletingAsksFirstAndKeepsTheChats() {
        fake.createFolder("Work", "", FolderRules())
        editor().use {
            shows("Work")
            onView(withContentDescription("Delete Work")).perform(click())
            shows("Delete the folder Work? The chats stay where they are.")
            onView(withText("Cancel")).perform(click())
            assertEquals(listOf("Work"), order())
            onView(withContentDescription("Delete Work")).perform(click())
            onView(withText("Delete")).perform(click())
            eventually { assertEquals(emptyList<String>(), order()) }
            shows("No folders yet.")
        }
    }

    @Test
    fun everyButtonIsAFingerHighAndTheTextIsTwelveSpOrMore() {
        fake.createFolder("Work", "star", FolderRules())
        fake.createFolder("A name that is quite a lot longer than the screen is wide, really", "", FolderRules())
        AppSettings(context).textPercent = 150
        editor().use { screen ->
            shows("Work")
            screen.onActivity { activity ->
                val dp = activity.resources.displayMetrics.density
                val root = activity.findViewById<View>(android.R.id.content)
                val buttons = views(root).filterIsInstance<Button>().filter { it.visibility == View.VISIBLE }
                assertTrue(buttons.size >= 9)
                for (b in buttons) {
                    assertTrue("${b.text} ${b.height}", b.height >= 48 * dp - 1)
                    assertTrue("${b.text} ${b.width}", b.width >= 48 * dp - 1)
                }
                for (t in views(root).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }) {
                    assertTrue("${t.text}", t.textSize >= android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, activity.resources.displayMetrics) - 0.5f)
                }
            }
        }
    }
}
