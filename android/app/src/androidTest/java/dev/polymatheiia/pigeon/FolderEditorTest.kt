package dev.polymatheiia.pigeon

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
            // At either end the button is not there, rather than dimmed: nothing is offered that does nothing.
            onView(withContentDescription("Move Work up")).check(doesNotExist())
            onView(withContentDescription("Move Misc down")).check(doesNotExist())
            onView(withContentDescription("Move Work down")).check(matches(isDisplayed()))
            onView(withContentDescription("Move Family up")).perform(click())
            eventually { assertEquals(listOf("Family", "Work", "Misc"), order()) }
            onView(withContentDescription("Move Work down")).perform(click())
            eventually { assertEquals(listOf("Family", "Misc", "Work"), order()) }
            eventually { onView(withContentDescription("Move Work down")).check(doesNotExist()) }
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
    fun aFolderCountsPeopleNotChats() {
        fake.addChat("c2", "Dan Example")
        val one = fake.createFolder("One", "", FolderRules())
        fake.addChatToFolder(one, "messenger", "c1")
        val two = fake.createFolder("Two", "", FolderRules())
        fake.addChatToFolder(two, "messenger", "c1")
        fake.addChatToFolder(two, "messenger", "c2")
        fake.createFolder("None", "", FolderRules())
        editor().use {
            shows("1 person")
            shows("2 people")
            shows("Nobody in it")
        }
    }

    @Test
    fun theFolderDialogForAChatIsTitledForWhatItDoes() {
        fake.createFolder("Work", "", FolderRules())
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(androidx.test.espresso.action.ViewActions.longClick())
            onView(withText("Add to folder")).perform(click())
            shows("Folders for Bob Example")
        }
    }

    @Test
    fun aNewFolderCanTakeRulesThatPutPeopleInByThemselves() {
        editor().use {
            onView(withId(R.id.folder_new)).perform(click())
            onView(withId(R.id.folder_name)).perform(replaceText("Urgent"))
            shows("Put people in automatically")
            for (id in listOf(R.id.folder_rule_groups, R.id.folder_rule_unread, R.id.folder_rule_muted)) {
                onView(withId(id)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            }
            onView(withText("Messenger")).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            onView(withText("Save")).perform(click())
            eventually { assertEquals(listOf("Urgent"), order()) }
            assertEquals(
                FolderRules(networks = listOf("messenger"), groupsOnly = true, unreadOnly = true, requests = false, excludeMuted = true),
                parseFolders(fake.folders()).single().rules,
            )
        }
    }

    @Test
    fun editingAFolderShowsItsRulesAndSavesTheChangedOnesBack() {
        val id = fake.createFolder("Work", "", FolderRules(networks = listOf("messenger"), requests = true))
        editor().use {
            shows("Work")
            onView(withContentDescription("Edit Work")).perform(click())
            onView(withId(R.id.folder_rule_requests)).perform(androidx.test.espresso.action.ViewActions.scrollTo())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()))
            onView(withId(R.id.folder_rule_groups)).perform(androidx.test.espresso.action.ViewActions.scrollTo())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.isNotChecked()))
            onView(withId(R.id.folder_rule_requests)).perform(click())
            onView(withId(R.id.folder_rule_unread)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            onView(withText("Save")).perform(click())
            eventually { assertEquals(FolderRules(networks = listOf("messenger"), unreadOnly = true), parseFolders(fake.folders()).single { it.id == id }.rules) }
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
            // The dialog that is still fading out can swallow a tap: tap again until the new one shows.
            eventually {
                try {
                    onView(withText("Delete the folder Work? The chats stay where they are.")).check(matches(isDisplayed()))
                } catch (e: Throwable) {
                    onView(withContentDescription("Delete Work")).perform(click())
                    throw e
                }
            }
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
                // New folder, and per folder Edit and Delete and the one move that is possible (none at the ends where it would do nothing).
                assertTrue(buttons.size >= 7)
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
