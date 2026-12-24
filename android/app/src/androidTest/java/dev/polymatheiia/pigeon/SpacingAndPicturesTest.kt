package dev.polymatheiia.pigeon

import android.content.Intent
import android.graphics.Rect
import android.view.View
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** What the review of every screen found: controls that touch each other or the edge, and rows with a hole in them. */
class SpacingAndPicturesTest {
    @get:Rule
    val permission = notifications()

    private val fake = FakeEngineApi()

    @Before
    fun setUp() {
        fake.addChat("t1", "Bob Example", request = true)
        fake.add("t1", "m1", "hello", 1000)
        fake.addChat("t2", "Ann Example")
        fake.add("t2", "m2", "hello", 1000)
        useFake(fake)
    }

    @After
    fun tearDown() = Engine.reset()

    private val space get() = context.resources.getDimensionPixelSize(R.dimen.space_s)

    private fun View.onScreen() = Rect().also { r -> val at = IntArray(2); getLocationOnScreen(at); r.set(at[0], at[1], at[0] + width, at[1] + height) }

    @Test
    fun acceptAndDeleteKeepApartAndAwayFromTheEdges() {
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "t1"), "Bob Example")).use { screen ->
            eventually {
                screen.onActivity { a ->
                    val accept = a.findViewById<View>(R.id.accept).onScreen()
                    val delete = a.findViewById<View>(R.id.delete_request).onScreen()
                    assertTrue("$accept", accept.width() > 0 && accept.left >= space)
                    assertTrue("$accept $delete", delete.left - accept.right >= space)
                    assertTrue("$delete", delete.right <= a.window.decorView.width - space)
                }
            }
        }
    }

    @Test
    fun newChatHasATitleAndItsFieldsKeepOffTheEdge() {
        launch<NewChatActivity>().use { screen ->
            onView(withId(R.id.mode_group)).perform(click())
            eventually {
                screen.onActivity { a ->
                    assertEquals(a.getString(R.string.new_chat), a.findViewById<TextView>(R.id.screen_title).text.toString())
                    for (id in listOf(R.id.mode_person, R.id.query, R.id.group_name, R.id.create_group)) {
                        assertTrue(a.resources.getResourceEntryName(id), a.findViewById<View>(id).onScreen().left >= space)
                    }
                    // The search for the group's people is on the screen without scrolling the form.
                    val seen = Rect()
                    val search = a.findViewById<View>(R.id.search)
                    assertTrue("the search is hidden", search.getGlobalVisibleRect(seen) && seen.height() == search.height)
                }
            }
        }
    }

    @Test
    fun theLoginSaysWhatItLogsInTo() {
        launch<LoginActivity>().use { screen ->
            screen.onActivity { a -> assertEquals("Log in to Messenger", a.findViewById<TextView>(R.id.screen_title).text.toString()) }
        }
    }

    @Test
    fun theShareListShowsEachChatsPicture() {
        val intent = Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hi")
        ActivityScenario.launch<ShareActivity>(intent).use { screen ->
            eventually {
                screen.onActivity { a ->
                    val row = a.findViewById<ListView>(R.id.chats).getChildAt(0)
                    assertNotNull("no row yet", row)
                    val picture = row.findViewById<ImageView>(R.id.picture)
                    assertEquals(View.VISIBLE, picture.visibility)
                    assertNotNull(picture.drawable)
                }
            }
        }
    }

    @Test
    fun theHeaderFadesWhereMoreIsBelow() {
        launch<ChatListActivity>().use { screen ->
            screen.onActivity { a -> assertTrue(a.findViewById<View>(R.id.header_scroll).isVerticalFadingEdgeEnabled) }
        }
    }

    @Test
    fun theButtonsOfTheAccountsDoNotTouch() {
        launch<AccountsActivity>().use { screen ->
            eventually {
                screen.onActivity { a ->
                    val second = a.findViewById<View>(R.id.add_messenger)
                    assertNotNull("not loaded yet", second)
                    // The button above it: Log out of the first account.
                    val list = second.parent as android.view.ViewGroup
                    val first = list.getChildAt(list.indexOfChild(second) - 1)
                    assertTrue("${second.top - first.bottom} px apart", second.top - first.bottom >= a.resources.getDimensionPixelSize(R.dimen.space_s))
                }
            }
        }
    }
}
