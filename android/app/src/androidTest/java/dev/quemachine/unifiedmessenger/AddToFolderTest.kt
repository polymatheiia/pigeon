package dev.quemachine.unifiedmessenger

import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class FolderMembershipTest {
    private fun row(vararg keys: ChatKey) = PersonRow(0, "x", "", 0, false, false, false, keys.first(), keys.map { Chat(it, "x", "", 0) })

    @Test
    fun aRowIsInAFolderIfAnyOfItsChatsIs() {
        val a = ChatKey("messenger", "a")
        val b = ChatKey("telegram", "b")
        assertEquals(true, FolderMembership.contains(listOf(row(a, b)), row(b)))
        assertEquals(true, FolderMembership.contains(listOf(row(b)), row(a, b)))
        assertEquals(false, FolderMembership.contains(listOf(row(ChatKey("messenger", "z"))), row(a, b)))
        assertEquals(false, FolderMembership.contains(emptyList(), row(a)))
    }
}

class AddToFolderTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
        addChat("g1", "Team Chat", isGroup = true)
        add("g1", "m2", "meeting", 2000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        Engine.reset()
    }

    private fun names(folder: Long) = parsePeopleRows(fake.folderPeople(folder)).map { it.name }

    @Test
    fun aPersonIsAddedAndTakenOutFromTheLongPressMenu() {
        val work = fake.createFolder("Work", "briefcase", FolderRules())
        fake.createFolder("Family", "", FolderRules())
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("Add to folder")).perform(click())
            shows("Work")
            onView(withText("Work")).check(matches(isNotChecked()))
            onView(withText("Work")).perform(click())
            eventually { assertEquals(listOf("Bob Example"), names(work)) }
            onView(withText("Work")).check(matches(isChecked()))
            onView(withText("Work")).perform(click())
            eventually { assertEquals(emptyList<String>(), names(work)) }
        }
    }

    @Test
    fun aMemberShowsAsCheckedWhenTheMenuOpensAgain() {
        val work = fake.createFolder("Work", "", FolderRules())
        fake.addChatToFolder(work, "messenger", "c1")
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("Add to folder")).perform(click())
            eventually { onView(withText("Work")).check(matches(isChecked())) }
        }
    }

    @Test
    fun aGroupIsAddedByItsChat() {
        val work = fake.createFolder("Work", "", FolderRules())
        launch<ChatListActivity>().use {
            shows("Team Chat")
            onView(withText("Team Chat")).perform(longClick())
            onView(withText("Add to folder")).perform(click())
            shows("Work")
            onView(withText("Work")).perform(click())
            eventually { assertEquals(listOf("Team Chat"), names(work)) }
        }
    }

    @Test
    fun withNoFolderTheMenuSaysSoAndOffersTheEditor() {
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("Add to folder")).perform(click())
            shows("No folders yet.")
            onView(withText("Edit folders")).perform(click())
            shows("New folder")
        }
    }
}
