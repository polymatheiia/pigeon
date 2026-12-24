package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import org.hamcrest.Matchers.allOf
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private val gone = matches(withEffectiveVisibility(Visibility.GONE))
private val visible = matches(withEffectiveVisibility(Visibility.VISIBLE))

/** Instagram beside Messenger, as the screens see them. Fakes only: nothing reaches Meta. */
class InstagramInboxTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val messenger = FakeEngineApi().apply { addChat("c1", "Bob Messenger") }
    private val ig = FakeSource("instagram", "Instagram").apply { addChat("c1", "Ines Gram") }

    @Before
    fun start() {
        showTextInNotifications()
        NewChat.reset()
        manager.cancelAll()
        eventually { assertEquals(0, manager.activeNotifications.count { it.id == Notifier.CHAT_NOTIFICATION }) }
        // Android sheds posts above 5 a second, and counts across tests.
        SystemClock.sleep(1000)
    }

    @After
    fun clean() {
        ThreadActivity.startLink = ThreadActivity.defaultStartLink
        NewChat.reset()
        manager.cancelAll()
    }

    private fun thread(id: String, name: String, network: String = "instagram") =
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey(network, id), name))

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun tags() = posted().map { addressOfTag(it.tag) }.sorted()

    @Test
    fun threadNamesInstagram() {
        useFake(messenger, ig)
        thread("c1", "Ines Gram").use {
            shows("via Instagram")
            shows("Ines Gram")
        }
    }

    @Test
    fun haltShowsOnInstagramAlone() {
        ig.currentState = SourceState(stopped = "checkpoint")
        useFake(messenger, ig)
        launch<ChatListActivity>().use {
            // The reason is in Settings; one network is named here, so the other is not stopped.
            shows(context.getString(R.string.networks_one_stopped, "Instagram"))
            shows("Bob Messenger")
            shows("Ines Gram")
        }
        thread("c1", "Ines Gram").use { eventually { onView(withId(R.id.send_box)).check(gone) } }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Messenger")).use {
            eventually { onView(withId(R.id.send_box)).check(visible) }
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf("yo"), messenger.sent) }
        }
        assertTrue(ig.sent.isEmpty())
    }

    @Test
    fun requestsAreInRequests() {
        ig.addChat("c9", "Stranger", unread = true, request = true)
        ig.deliver("c9", "r1", "hello you", 1000, notify = false)
        useFake(messenger, ig)
        launch<ChatListActivity>().use {
            shows("Requests (1)")
            // Not among All or Unread.
            onView(withText("Stranger")).check(doesNotExist())
            onView(withId(R.id.filter_unread)).perform(click())
            onView(withText("Stranger")).check(doesNotExist())
            onView(withId(R.id.filter_requests)).perform(click())
            shows("Stranger")
        }
        thread("c9", "Stranger").use {
            shows("hello you")
            // No reply box until it is accepted.
            eventually { onView(withId(R.id.request_box)).check(visible) }
            onView(withId(R.id.send_box)).check(gone)
            onView(withId(R.id.accept)).perform(click())
            eventually { onView(withId(R.id.send_box)).check(visible) }
        }
        assertEquals(listOf("c9"), ig.accepted)
        assertTrue(messenger.accepted.isEmpty())
    }

    @Test
    fun deleteNoteSaysInstagram() {
        ig.addChat("c9", "Stranger", unread = true, request = true)
        ig.deliver("c9", "r1", "hello you", 1000, notify = false)
        useFake(messenger, ig)
        thread("c9", "Stranger").use {
            eventually { onView(withId(R.id.delete_request)).check(visible) }
            onView(withId(R.id.delete_request)).perform(click())
            shows("Delete this request? It is deleted on Instagram too.")
            eventually { onView(withText("Delete")).perform(click()) }
            eventually { assertEquals(listOf("c9"), ig.deleted) }
        }
        assertTrue(messenger.deleted.isEmpty())
    }

    @Test
    fun strangerDoesNotNotify() {
        ig.addChat("c9", "Stranger", request = true)
        useFake(messenger, ig)
        openEngine()
        ig.deliver("c9", "r1", "hello you", 1000, notify = true)
        // Long enough for a post that was wrongly made.
        SystemClock.sleep(1500)
        assertEquals(emptyList<String>(), tags())

        // A chat that is not a request does.
        ig.deliver("c1", "m1", "hi", 2000, notify = true)
        eventually { assertEquals(listOf("um://chat/instagram/c1"), tags()) }
    }

    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single()
        val filled = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence("reply", text) })
        action.actionIntent.send(context, 0, filled)
    }

    @Test
    fun notificationNamesInstagramAndRepliesToIt() {
        useFake(messenger, ig)
        openEngine()
        ig.deliver("c1", "m1", "from instagram", 1000)
        eventually { assertEquals(listOf("um://chat/instagram/c1"), tags()) }
        val note = posted().single().notification
        assertEquals("Instagram", note.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())

        reply(note, "ok")
        eventually { assertEquals(listOf("c1" to "ok"), ig.sent) }
        assertEquals(listOf("c1"), ig.markedRead)
        assertTrue(messenger.sent.isEmpty())
    }

    private val share = "Funny cat\n\nhttps://www.instagram.com/reel/abc/"

    private fun startedLinks(): MutableList<Intent> {
        val started = java.util.concurrent.CopyOnWriteArrayList<Intent>()
        // Nothing is launched: the intent is only kept.
        ThreadActivity.startLink = { _, intent -> started.add(intent) }
        return started
    }

    @Test
    fun shareShowsOpenInInstagram() {
        ig.deliver("c1", "s1", share, 1000, notify = false)
        useFake(messenger, ig)
        val started = startedLinks()
        thread("c1", "Ines Gram").use {
            shows("Funny cat\n\nhttps://www.instagram.com/reel/abc/")
            shows("Open in Instagram")
            onView(withText("Open in Instagram")).perform(click())
            eventually { assertEquals(1, started.size) }
        }
        assertEquals(Intent.ACTION_VIEW, started.single().action)
        assertEquals("https://www.instagram.com/reel/abc/", started.single().data.toString())
    }

    @Test
    fun onlyInstagramLinksOpen() {
        val bodies = listOf(
            "https://evil.example/ look",
            "intent://scan/#Intent;scheme=zxing;end",
            "javascript:alert(1)",
            "https://instagram.com.evil.example/reel/abc/",
            "https://evil.example/?u=https://instagram.com.evil.example/",
            "https://notinstagram.com/p/1/",
            "instagram://media?id=1",
            "https://user@www.instagram.com/p/1/",
        )
        bodies.forEachIndexed { i, body -> ig.deliver("c1", "x$i", body, 1000L + i, notify = false) }
        useFake(messenger, ig)
        thread("c1", "Ines Gram").use {
            shows(bodies.last())
            SystemClock.sleep(500)
            onView(allOf(withText("Open in Instagram"), isDisplayed())).check(doesNotExist())
        }
    }

    @Test
    fun linkParsing() {
        assertEquals("https://www.instagram.com/p/xyz/", instagramLink("see https://www.instagram.com/p/xyz/."))
        assertEquals("http://instagram.com/", instagramLink("http://instagram.com/"))
        assertEquals("https://instagram.com", instagramLink("<https://instagram.com>"))
        assertEquals(
            "https://www.instagram.com/p/1/",
            instagramLink("https://evil.example/ https://www.instagram.com/p/1/"),
        )
        assertNull(instagramLink("instagram.com/p/1/"))
        assertNull(instagramLink("https://instagram.com.evil.example/"))
        assertNull(instagramLink("https://evil.example/https://instagram.com/"))
        assertNull(instagramLink("ftp://instagram.com/x"))
        assertNull(instagramLink(""))
    }

    @Test
    fun messengerLinkToInstagramDoesNotShowTheButton() {
        messenger.add("c1", "m9", share, 5000)
        useFake(messenger, ig)
        thread("c1", "Bob Messenger", "messenger").use {
            shows("Funny cat\n\nhttps://www.instagram.com/reel/abc/")
            SystemClock.sleep(500)
            onView(allOf(withText("Open in Instagram"), isDisplayed())).check(doesNotExist())
        }
    }

    @Test
    fun voiceIsM4A() {
        useFake(messenger, ig)
        openEngine()
        assertEquals(VoiceFormat.M4A, Engine.inbox(messenger).source("instagram").voice)
        assertFalse(ig.voice == VoiceFormat.OGG_OPUS)
    }

    @Test
    fun groupAndDirectBothOpen() {
        ig.addChat("g1", "The Group", isGroup = true)
        ig.deliver("g1", "g-m1", "hello group", 1000, notify = false)
        ig.deliver("c1", "d-m1", "hello direct", 2000, notify = false)
        useFake(messenger, ig)
        launch<ChatListActivity>().use {
            shows("The Group")
            onView(withText("The Group")).perform(click())
            shows("hello group")
            shows("via Instagram")
            androidx.test.espresso.Espresso.pressBack()
            shows("Ines Gram")
            onView(withText("Ines Gram")).perform(click())
            shows("hello direct")
            eventually { onView(withId(R.id.send_box)).check(visible) }
        }
    }

    @Test
    fun newChatCanGoToInstagram() {
        ig.people = listOf(Person("p-ines", "Ines Person"))
        useFake(messenger, ig)
        ActivityScenario.launch(NewChatActivity::class.java).use {
            // More than one account takes chats: which one is asked.
            eventually { onView(withId(R.id.account)).check(visible) }
            onView(withId(R.id.account)).perform(click())
            onView(withText("Instagram")).perform(click())

            onView(withId(R.id.query)).perform(replaceText("Ines"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Ines Person")
            onView(withText("Ines Person")).perform(click())
            eventually { assertEquals(listOf("p-ines"), ig.started) }
        }
        assertEquals(listOf("Ines"), ig.searched)
        assertTrue(messenger.started.isEmpty())
        assertTrue(messenger.searched.isEmpty())
    }
}
