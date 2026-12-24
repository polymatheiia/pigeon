package dev.polymatheiia.pigeon

import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private fun gone(text: String) = eventually { onView(withText(text)).check(doesNotExist()) }

class FolderTabModelTest {
    private fun folder(id: Long, name: String, unread: Int = 0, muted: Int = 0, icon: String = "") =
        Folder(id, name, icon, 0, FolderRules(), 3, unread, muted)

    @Test
    fun allIsFirstAndHasNoFolderBehindIt() {
        val tabs = FolderTabs.model(listOf(folder(7, "Work"), folder(8, "Family")), allUnread = 2, allMuted = 0)
        assertEquals(listOf("All", "Work", "Family"), tabs.map { it.name })
        assertEquals(listOf(0L, 7L, 8L), tabs.map { it.folderID })
        assertTrue(tabs.first().isAll)
        assertFalse(tabs.drop(1).any { it.isAll })
    }

    @Test
    fun theCountIsInTheVisibleTextAndTheSpokenName() {
        val tabs = FolderTabs.model(listOf(folder(7, "Work", unread = 3, muted = 2), folder(8, "Family")), allUnread = 5, allMuted = 0)
        assertEquals("All 5", tabs[0].text)
        assertEquals("All, 5 unread", tabs[0].spoken)
        assertEquals("Work 3", tabs[1].text)
        assertEquals("Work, 3 unread, 2 more unread in muted chats", tabs[1].spoken)
        assertEquals("Family", tabs[2].text)
        assertEquals("Family", tabs[2].spoken)
    }

    @Test
    fun theCountIsOneNumberAndTheMutedOnesAreOnlySpoken() {
        val tabs = FolderTabs.model(listOf(folder(7, "Work", unread = 3, muted = 2), folder(8, "Quiet", muted = 4), folder(9, "Plain")), allUnread = 5, allMuted = 1)
        assertEquals(listOf(5, 3, 0, 0), tabs.map { it.count })
        assertEquals(listOf("All 5", "Work 3", "Quiet", "Plain"), tabs.map { it.text })
        assertEquals("All, 5 unread, 1 more unread in muted chats", tabs[0].spoken)
    }

    @Test
    fun onlyMutedUnreadIsSaidInWordsAndNotCountedInTheBadge() {
        val tab = FolderTabs.model(listOf(folder(7, "Quiet", unread = 0, muted = 4)), 0, 0)[1]
        assertEquals("Quiet", tab.text)
        assertEquals("Quiet, 4 unread in muted chats", tab.spoken)
    }

    @Test
    fun theFixedIconSetIsKnownAndAnythingElseHasNoIcon() {
        assertTrue(FolderIcons.names.size >= 6)
        assertTrue(FolderIcons.names.all { FolderIcons.drawable(it) != 0 })
        assertEquals(0, FolderIcons.drawable(""))
        assertEquals(0, FolderIcons.drawable("not an icon"))
    }
}

class FolderTabsTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example", unread = true)
        add("c1", "m1", "hello there", 1000)
        addChat("c2", "Dan Example")
        add("c2", "m2", "newest", 3000)
        addChat("c3", "Una Unread", unread = true)
        add("c3", "m3", "psst", 2000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun work(): Long = fake.createFolder("Work", "briefcase", FolderRules()).also { fake.addChatToFolder(it, "messenger", "c1") }

    private fun ActivityScenario<ChatListActivity>.tab(text: String): TextView {
        var found: TextView? = null
        eventually {
            onActivity { a -> found = tabs(a.findViewById(R.id.folder_tabs)).firstOrNull { it.text.toString() == text } }
            check(found != null) { "no tab $text" }
        }
        return found!!
    }

    private fun tabs(view: View): List<TextView> =
        if (view is TextView) listOf(view) else if (view is ViewGroup) (0 until view.childCount).flatMap { tabs(view.getChildAt(it)) } else emptyList()

    private fun info(view: View) = AccessibilityNodeInfoCompat.wrap(view.createAccessibilityNodeInfo())

    @Test
    fun noFoldersMeansNoTabBar() {
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            screen.onActivity { assertEquals(View.GONE, it.findViewById<View>(R.id.folder_tabs).visibility) }
        }
    }

    @Test
    fun theTabsAreATabListForAScreenReader() {
        work()
        fake.createFolder("Family", "", FolderRules())
        launch<ChatListActivity>().use { screen ->
            val all = screen.tab("All 2")
            val work = screen.tab("Work 1")
            assertEquals("Work, 1 unread", info(work).contentDescription.toString())
            assertEquals("Tab", info(work).roleDescription.toString())
            assertEquals("Tab", info(all).roleDescription.toString())
            assertTrue(info(all).isSelected)
            assertFalse(info(work).isSelected)
            assertEquals(0, info(all).collectionItemInfo.columnIndex)
            assertEquals(1, info(work).collectionItemInfo.columnIndex)
            screen.onActivity { activity ->
                val bar = info(activity.findViewById(R.id.folder_tabs))
                assertEquals(3, bar.collectionInfo.columnCount)
                assertEquals("Folders", bar.contentDescription.toString())
            }
            work.post { work.performClick() }
            eventually { assertTrue(info(screen.tab("Work 1")).isSelected) }
        }
    }

    @Test
    fun aTabShowsThatFoldersPeopleAndAllShowsEveryone() {
        work()
        launch<ChatListActivity>().use { screen ->
            shows("Dan Example")
            onView(withId(R.id.folder_tabs)).check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed()))
            screen.tab("Work 1").let { t -> screen.onActivity { t.performClick() } }
            gone("Dan Example")
            gone("Una Unread")
            shows("Bob Example")
            screen.tab("All 2").let { t -> screen.onActivity { t.performClick() } }
            shows("Dan Example")
            shows("Una Unread")
        }
    }

    @Test
    fun theChosenTabSurvivesANewInstance() {
        work()
        launch<ChatListActivity>().use { screen ->
            shows("Dan Example")
            screen.tab("Work 1").let { t -> screen.onActivity { t.performClick() } }
            gone("Dan Example")
            screen.recreate()
            shows("Bob Example")
            gone("Dan Example")
        }
    }

    @Test
    fun aFolderThatIsDeletedFallsBackToAll() {
        val id = work()
        launch<ChatListActivity>().use { screen ->
            shows("Dan Example")
            screen.tab("Work 1").let { t -> screen.onActivity { t.performClick() } }
            gone("Dan Example")
            fake.deleteFolder(id)
            shows("Dan Example")
            screen.onActivity { assertEquals(View.GONE, it.findViewById<View>(R.id.folder_tabs).visibility) }
        }
    }

    @Test
    fun theTabsAndFiltersScrollSidewaysInsteadOfWrapping() {
        AppSettings(context).textPercent = 150
        work()
        for (i in 1..6) fake.createFolder("Folder number $i", "", FolderRules())
        launch<ChatListActivity>().use { screen ->
            screen.tab("Work 1")
            screen.onActivity { a ->
                assertTrue(a.findViewById<View>(R.id.folder_tabs) is HorizontalScrollView)
                assertTrue(a.findViewById<View>(R.id.filters).parent is HorizontalScrollView)
                val dp = a.resources.displayMetrics.density
                for (view in tabs(a.findViewById(R.id.folder_tabs)) + tabs(a.findViewById(R.id.filters))) {
                    assertEquals("${view.text}", 1, view.maxLines)
                    assertTrue("${view.text} is ${view.height} px", view.height >= 48 * dp)
                    assertTrue("${view.text} is ${view.width} px", view.width >= 48 * dp)
                }
            }
        }
    }

    @Test
    fun aTabDrawsItsUnreadCountInAPillAndOnlySpeaksTheMutedOnes() {
        fake.addChat("c4", "Quiet Chat", muted = true)
        fake.addChatToFolder(work(), "messenger", "c4")
        fake.deliver("c4", "m9", "quiet news", 5000)
        launch<ChatListActivity>().use { screen ->
            val tab = screen.tab("Work 1")
            screen.onActivity { activity ->
                assertEquals("Work, 1 unread, 1 more unread in muted chats", tab.contentDescription.toString())
                val text = tab.text as android.text.Spanned
                val pill = text.getSpans(0, text.length, CountPill::class.java).single()
                assertEquals("1", text.substring(text.getSpanStart(pill), text.getSpanEnd(pill)))
                val palette = LookChoices.resolved(AppSettings(context), activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES)
                val picture = android.graphics.Bitmap.createBitmap(tab.width, tab.height, android.graphics.Bitmap.Config.ARGB_8888)
                tab.draw(android.graphics.Canvas(picture))
                val filled = (0 until picture.width).filter { x -> (0 until picture.height).any { y -> picture.getPixel(x, y) == palette.accent } }
                assertTrue("no pill is drawn", filled.isNotEmpty())
                assertTrue("the pill is cut", filled.first() > 0 && filled.last() <= tab.width - tab.paddingEnd)
            }
        }
    }

    @Test
    fun aTabWithoutUnreadChatsHasNoPill() {
        fake.createFolder("Empty", "", FolderRules())
        launch<ChatListActivity>().use { screen ->
            val tab = screen.tab("Empty")
            assertFalse(tab.text is android.text.Spanned && (tab.text as android.text.Spanned).getSpans(0, tab.text.length, CountPill::class.java).isNotEmpty())
        }
    }

    @Test
    fun theFilterButtonsKeepTheirIdsAndWorkInsideAFolder() {
        work()
        launch<ChatListActivity>().use { screen ->
            screen.tab("Work 1").let { t -> screen.onActivity { t.performClick() } }
            shows("Bob Example")
            onView(withId(R.id.filter_unread)).perform(click())
            shows("Bob Example")
            onView(withId(R.id.filter_snoozed)).perform(click())
            gone("Bob Example")
        }
    }
}
