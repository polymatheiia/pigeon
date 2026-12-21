package dev.polymatheiia.pigeon

import android.graphics.drawable.LayerDrawable
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A search result has the chat list's row look: time, the network's mark, words for what it is. */
class SearchResultsLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "the lake house", 1000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF2E7D32.toInt()
        fake.searchHits = listOf(
            SearchHit(ChatKey("messenger", "c1"), "Bob Example", false, "m5", "lake day", System.currentTimeMillis() - 60_000, true),
            SearchHit(ChatKey("messenger", "c9"), "Team Example", true, "", "Team Example", 0, false),
        )
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun texts(view: View): List<TextView> =
        if (view is TextView) listOf(view) else if (view is android.view.ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()

    @Test
    fun aMessageResultHasTimeMarkAndBadgesInWords() {
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            onView(withId(R.id.search)).perform(replaceText("lake"))
            shows("lake day")
            screen.onActivity { activity ->
                val list = activity.findViewById<ListView>(R.id.search_results)
                val row = (0 until list.childCount).map { list.getChildAt(it) }.first { it.findViewById<TextView>(R.id.preview).text == "lake day" }
                val p = LookChoices.resolved(AppSettings(context), Look.of(activity).dark)
                assertEquals(ChatRows.time(System.currentTimeMillis() - 60_000, System.currentTimeMillis(), hour24 = Times.hour24(context)), row.findViewById<TextView>(R.id.time).text.toString())
                assertEquals("Messenger", row.findViewById<TextView>(R.id.network).contentDescription.toString())
                assertNotNull("the mark", row.findViewById<TextView>(R.id.network).compoundDrawablesRelative[0])
                assertEquals(p.onSurface, row.findViewById<TextView>(R.id.name).currentTextColor)
                assertEquals(listOf("Message", "From you"), texts(row.findViewById(R.id.badges)).map { it.text.toString() })
                assertTrue(row.height >= 64 * row.resources.displayMetrics.density - 1)
                ScreenRules.check(activity.window.decorView)
            }
        }
    }

    @Test
    fun aChatResultSaysChatAndGroup() {
        launch<ChatListActivity>().use { screen ->
            shows("Bob Example")
            onView(withId(R.id.search)).perform(replaceText("team"))
            eventually {
                screen.onActivity { activity ->
                    val list = activity.findViewById<ListView>(R.id.search_results)
                    val badges = (0 until list.childCount).map { list.getChildAt(it) }
                        .map { texts(it.findViewById(R.id.badges)).map { t -> t.text.toString() } }
                    assertTrue(badges.toString(), listOf("Chat", "Group") in badges)
                }
            }
        }
    }
}
