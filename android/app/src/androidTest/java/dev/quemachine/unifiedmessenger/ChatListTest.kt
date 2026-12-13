package dev.quemachine.unifiedmessenger

import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.junit.Rule
import org.junit.Test

private val gone = matches(withEffectiveVisibility(Visibility.GONE))
private val visible = matches(withEffectiveVisibility(Visibility.VISIBLE))

class ChatListTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @Test
    fun showsADeliveredChatAndOpensIt() {
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            shows("hello there")
            onView(withId(R.id.log_in)).check(gone)

            fake.deliver("c1", "m2", "and again", 2000)
            shows("and again")

            onView(androidx.test.espresso.matcher.ViewMatchers.withText("Bob Example")).perform(click())
            eventually { onView(withId(R.id.send)).check(visible) }
        }
    }

    @Test
    fun offersLoginOnlyWhenNotLoggedIn() {
        fake.isLoggedIn = false
        fake.hasHistory = false
        useFake(fake)
        launch<ChatListActivity>().use {
            eventually { onView(withId(R.id.log_in)).check(visible) }
            onView(withId(R.id.notice)).check(gone)
        }
    }

    @Test
    fun saysWhenHistoryIsNotSetUp() {
        fake.hasHistory = false
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Encrypted history is not set up.")
        }
    }

    @Test
    fun haltShowsTheReasonAndNoActions() {
        fake.isLoggedIn = false
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("hello there")
            fake.halt("checkpoint")
            shows("Stopped: checkpoint. Nothing more is sent to Messenger.")
            onView(withId(R.id.log_in)).check(gone)
        }
    }
}
