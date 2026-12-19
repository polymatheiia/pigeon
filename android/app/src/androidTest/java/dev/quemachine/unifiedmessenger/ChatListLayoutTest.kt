package dev.quemachine.unifiedmessenger

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The chat list's header never takes the list's room, its actions are all reachable, and an empty list says why. */
class ChatListLayoutTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @Before fun start() = AppSettings(context).clear()

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun <T> ActivityScenario<ChatListActivity>.read(block: (ChatListActivity) -> T): T {
        var out: T? = null
        onActivity { out = block(it) }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    @Test
    fun withEveryPromptAndBannerShownTheListKeepsMostOfTheScreenAtTwoHundredPercentText() {
        val before = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        try {
            putSetting("system", "font_scale", "2.0")
            useFake(fake)
            launch<ChatListActivity>().use { screen ->
                shows("Bob Example")
                screen.onActivity { activity ->
                    // Everything that can be asked for at once, as on a fresh install with two stopped networks.
                    for (id in listOf(R.id.log_in, R.id.log_in_telegram, R.id.add_instagram, R.id.log_in_instagram, R.id.new_chat_telegram, R.id.add_whatsapp, R.id.allow_background, R.id.reconnect, R.id.folder_tabs)) {
                        activity.findViewById<View>(id).visibility = View.VISIBLE
                    }
                    for (id in listOf(R.id.halt, R.id.connection, R.id.error, R.id.notice)) {
                        activity.findViewById<TextView>(id).apply { text = "Something is wrong with this network and it needs your attention soon"; visibility = View.VISIBLE }
                    }
                }
                eventually {
                    val (list, content) = screen.read { it.findViewById<ListView>(R.id.chats).height to it.findViewById<View>(android.R.id.content).height }
                    assertTrue("the list is $list of $content", list >= content / 2)
                }
                // What does not fit is reached by scrolling the header.
                assertTrue(screen.read { it.findViewById<View>(R.id.header_scroll).canScrollVertically(1) })
            }
        } finally {
            putSetting("system", "font_scale", before.toString())
        }
    }

    @Test
    fun theLessUsedActionsAreBehindMoreAndTheOthersAreInViewWithoutSideScrolling() {
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            for (id in listOf(R.id.new_chat, R.id.suggestions, R.id.more_open)) onView(withId(id)).check(matches(isDisplayed()))
            assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.more_panel).visibility })
            onView(withId(R.id.more_open)).perform(click())
            for (id in listOf(R.id.backup_open, R.id.show_log, R.id.folders_open, R.id.settings_open)) onView(withId(id)).check(matches(isDisplayed()))
            onView(withId(R.id.more_open)).perform(click())
            assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.more_panel).visibility })
            // The toolbar wraps: nothing in it is clipped at the side.
            val width = screen.read { it.findViewById<View>(R.id.toolbar).width }
            val toolbar = screen.read { it.findViewById<ViewGroup>(R.id.toolbar) }
            for (i in 0 until toolbar.childCount) assertTrue(toolbar.getChildAt(i).right <= width)
        }
    }

    @Test
    fun theRowsThatScrollSidewaysFadeAtTheEdgeToSayThereIsMore() {
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            screen.onActivity { a ->
                assertTrue((a.findViewById<View>(R.id.filters).parent as android.widget.HorizontalScrollView).isHorizontalFadingEdgeEnabled)
                assertTrue(a.findViewById<android.widget.HorizontalScrollView>(R.id.folder_tabs).isHorizontalFadingEdgeEnabled)
            }
        }
    }

    @Test
    fun theTwoRowsOfChoicesDoNotBothSayAll() {
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            assertEquals("Everything", screen.read { it.findViewById<Button>(R.id.filter_all).text.toString() })
        }
    }

    @Test
    fun anEmptyListSaysWhyAndWhatToDo() {
        val empty = FakeEngineApi()
        useFake(empty)
        launch<ChatListActivity>().use { screen ->
            eventually { assertEquals("No chats yet. Log in to a network above.", screen.read { it.findViewById<TextView>(R.id.empty).text.toString() }) }
            assertEquals(View.VISIBLE, screen.read { it.findViewById<View>(R.id.empty).visibility })
            onView(withId(R.id.filter_unread)).perform(click())
            eventually { assertEquals("Nothing unread.", screen.read { it.findViewById<TextView>(R.id.empty).text.toString() }) }
            onView(withId(R.id.filter_snoozed)).perform(click())
            eventually { assertEquals("Nothing is snoozed.", screen.read { it.findViewById<TextView>(R.id.empty).text.toString() }) }
            onView(withId(R.id.filter_requests)).perform(click())
            eventually { assertEquals("No message requests.", screen.read { it.findViewById<TextView>(R.id.empty).text.toString() }) }
        }
    }

    @Test
    fun aChatInTheListHidesTheEmptyText() {
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.empty).visibility })
        }
    }

    @Test
    fun aFolderWithNobodyInItSaysSo() {
        fake.createFolder("Work", "", FolderRules())
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            onView(withText("Work")).perform(click())
            eventually { assertEquals("Nobody is in Work. Long-press a chat and choose Add to folder.", screen.read { it.findViewById<TextView>(R.id.empty).text.toString() }) }
        }
    }
}
