package dev.quemachine.unifiedmessenger

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import dev.quemachine.unifiedmessenger.FakeTd.Companion.authState
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupChatID
import dev.quemachine.unifiedmessenger.FakeTd.Companion.basicGroupType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.chat
import dev.quemachine.unifiedmessenger.FakeTd.Companion.message
import dev.quemachine.unifiedmessenger.FakeTd.Companion.privateType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.supergroupChatID
import dev.quemachine.unifiedmessenger.FakeTd.Companion.supergroupType
import dev.quemachine.unifiedmessenger.FakeTd.Companion.user
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Searching, starting a chat and making a group on Telegram, and the screens that offer them. */
class TelegramNewChatTest {
    @get:Rule val permission = notifications()

    private val dir = File(context.cacheDir, "telegram-new-chat-test")
    private val key = ByteArray(32) { (it * 13 + 7).toByte() }
    private val links = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        people = listOf(Person("p1", "Messenger Person"))
    }
    private lateinit var td: FakeTd
    private lateinit var session: TelegramSession
    private lateinit var source: TelegramSource
    private val me = 42L

    private val ann = user(11, "Ann", "Example", contact = true)
    private val annOther = user(12, "Ann", "Other", contact = true)
    private val bob = user(13, "Bob", "Plain", contact = true)
    private val stranger = user(16, "Strange", "Person")
    private val robot = user(15, "Robot", bot = true)

    @Before
    fun clean() {
        NewChat.reset()
        dir.deleteRecursively()
    }

    @After
    fun close() {
        NewChat.reset()
        Engine.reset()
        if (this::session.isInitialized) session.close()
        if (this::td.isInitialized) td.close()
        dir.deleteRecursively()
    }

    private fun said(chat: Long, id: Long, text: String, from: Long = chat) = message(chat, id, text, from = from)

    /** Telegram beside Messenger through the Engine, logged in, with [chats] and the people TDLib knows. */
    private fun start(
        chats: List<JSONObject> = listOf(chat(1, privateType(1), "Alice A", last = message(1, 5, "hi", from = me, outgoing = true))),
        entities: List<JSONObject> = emptyList(),
        script: FakeTd.() -> Unit = {},
    ) {
        useFake(fake)
        td = FakeTd {
            scriptReady(me)
            scriptChats(chats, listOf(user(1, "Alice", "A", contact = true), user(me, "Me")) + entities)
            scriptSending(me)
            scriptNewChats()
            for (person in listOf(ann, annOther, bob, stranger, robot)) users[person.getLong("id")] = person
            script()
        }
        Engine.extraSources = listOf { emit ->
            session = TelegramSession(dir, key, { td }, 12345, "hash-abc") { emit(it) }
            TelegramSource(session, context, link = { id, group -> links += id to group }).also {
                it.emit = emit
                source = it
            }
        }
        openEngine()
        td.update(authState("authorizationStateReady"))
        eventually { assertEquals(chats.size, source.chats().size) }
    }

    @Test
    fun blankSearchMakesNoRequest() {
        start()
        assertEquals(emptyList<Person>(), source.search(""))
        assertEquals(emptyList<Person>(), source.search("   "))
        assertEquals(emptyList<Person>(), source.search("@"))
        assertEquals(emptyList<Person>(), source.search(" @ "))
        assertEquals(0, td.requests("searchContacts").size + td.requests("searchPublicChat").size + td.requests("getUser").size)
    }

    @Test
    fun searchFindsContactsByName() {
        start()
        assertEquals(listOf(Person("11", "Ann Example"), Person("12", "Ann Other")), source.search("ann"))
        val asked = td.requests("searchContacts").single()
        assertEquals("ann", asked.getString("query"))
        assertEquals(20, asked.getInt("limit"))
        // Only contacts, and nobody who is not a person.
        assertEquals(emptyList<Person>(), source.search("strange"))
        assertEquals(listOf(Person("13", "Bob Plain")), source.search(" Bob "))
    }

    @Test
    fun atUsernameFindsOnlyUsers() {
        start {
            publicChats["ann_e"] = chat(11, privateType(11), "Ann Example")
            publicChats["newsroom"] = chat(supergroupChatID(8), supergroupType(8, channel = true), "News")
            publicChats["mygroup"] = chat(basicGroupChatID(6), basicGroupType(6), "Group")
            publicChats["robot_bot"] = chat(15, privateType(15), "Robot")
        }
        assertEquals(listOf(Person("11", "Ann Example")), source.search("@ann_e"))
        assertEquals("ann_e", td.requests("searchPublicChat").single().getString("username"))
        assertEquals(emptyList<Person>(), source.search("@newsroom"))
        assertEquals(emptyList<Person>(), source.search("@mygroup"))
        assertEquals(emptyList<Person>(), source.search("@robot_bot"))
        // A name nobody has is not an error.
        assertEquals(emptyList<Person>(), source.search("@nobody_at_all"))
        // A username search never looks in the contacts.
        assertEquals(0, td.requests("searchContacts").size)
    }

    @Test
    fun startChatTwiceGivesOneChat() {
        start()
        val first = source.startChat("16")
        val second = source.startChat("16")
        assertEquals("16", first)
        assertEquals(first, second)
        assertEquals(false, td.requests("createPrivateChat").first().getBoolean("force"))
        // Listed at once, though it has no message, and the owner's own choice: not a request.
        val chats = source.chats().filter { it.key.id == "16" }
        assertEquals(1, chats.size)
        assertEquals("Strange Person", chats.single().name)
        assertFalse(chats.single().request)
        assertFalse(chats.single().isGroup)
        eventually { assertEquals(listOf("1" to false, "16" to false), links.toList()) }
        // And it stays accepted after a restart.
        assertTrue(File(dir, "accepted").readText().lines().contains("16"))
    }

    @Test
    fun startChatRefusesWhatIsNotAPerson() {
        start()
        assertThrows(IllegalArgumentException::class.java) { source.startChat("not a number") }
        assertThrows(IllegalStateException::class.java) { source.startChat("999") }
        assertEquals(0, td.requests("createPrivateChat").size)
    }

    @Test
    fun groupNeedsNameAndTwoPeople() {
        start()
        assertThrows(IllegalArgumentException::class.java) { source.createGroup("", listOf("11", "12")) }
        assertThrows(IllegalArgumentException::class.java) { source.createGroup("  ", listOf("11", "12")) }
        assertThrows(IllegalArgumentException::class.java) { source.createGroup("Weekend", listOf("11")) }
        assertThrows(IllegalArgumentException::class.java) { source.createGroup("Weekend", listOf("11", "11")) }
        assertThrows(IllegalArgumentException::class.java) { source.createGroup("Weekend", listOf("11", "x")) }
        assertEquals(0, td.requests("createNewBasicGroupChat").size)

        val id = source.createGroup(" Weekend ", listOf("11", "12"))
        val asked = td.requests("createNewBasicGroupChat").single()
        assertEquals("Weekend", asked.getString("title"))
        assertEquals(listOf(11L, 12L), (0 until 2).map { asked.getJSONArray("user_ids").getLong(it) })
        val made = source.chats().single { it.key.id == id }
        assertEquals("Weekend", made.name)
        assertTrue(made.isGroup)
        eventually { assertEquals(listOf("1" to false, id to true), links.toList()) }
    }

    @Test
    fun aMemberTelegramWouldNotAddDoesNotStopTheGroup() {
        start { groupFailedMembers = listOf(12) }
        val id = source.createGroup("Weekend", listOf("11", "12"))
        assertTrue(source.chats().any { it.key.id == id })
    }

    @Test
    fun timeoutOnCreateIsMaybeCreated() {
        start { onAsync("createNewBasicGroupChat") { _, _ -> } }
        val pool = Executors.newSingleThreadExecutor()
        val outcome = pool.submit<Throwable?> { runCatching { source.createGroup("Weekend", listOf("11", "12")) }.exceptionOrNull() }
        eventually { assertEquals(1, td.requests("createNewBasicGroupChat").size) }
        // No answer ever comes: the connection goes away under the call.
        session.close()
        val failure = outcome.get(5, TimeUnit.SECONDS)!!
        assertTrue(failure.message, failure.groupMaybeCreated())
        pool.shutdown()
    }

    @Test
    fun aRefusalIsNotMaybeCreated() {
        start { groupError = FakeTd.error(400, "USER_PRIVACY_RESTRICTED") }
        val failure = assertThrows(IllegalStateException::class.java) { source.createGroup("Weekend", listOf("11", "12")) }
        assertFalse(failure.message, failure.groupMaybeCreated())
        assertEquals("Telegram refused: user privacy restricted", failure.message)
    }

    @Test
    fun deleteDialogNamesTelegram() {
        start(
            listOf(chat(9, privateType(9), "Stranger Nine", unread = 1, last = said(9, 3, "do I know you?"))),
            entities = listOf(user(9, "Stranger", "Nine")),
        )
        eventually { assertTrue(source.chats().single().request) }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("telegram", "9"), "Stranger Nine")).use {
            eventually { onView(withId(R.id.delete_request)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.delete_request)).perform(click())
            // Telegram's words: a request deleted here is not deleted for the sender.
            eventually {
                onView(withText("Delete this request? It is deleted from this phone only. The sender is not told."))
                    .inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            }
            onView(withText("Cancel")).inRoot(isDialog()).perform(click())
            assertEquals(0, td.requests("deleteChatHistory").size)
        }
    }

    @Test
    fun newChatButtonsForEachNetwork() {
        // Without a Telegram account there is only Messenger's.
        useFake(fake)
        ActivityScenario.launch(ChatListActivity::class.java).use {
            shows("Bob Example")
            onView(withId(R.id.new_chat)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            onView(withId(R.id.new_chat_telegram)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        }
        start()
        ActivityScenario.launch(ChatListActivity::class.java).use {
            shows("Alice A")
            eventually { onView(withId(R.id.new_chat_telegram)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.new_chat)).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            // Telegram's button searches Telegram.
            onView(withId(R.id.new_chat_telegram)).perform(click())
            onView(withId(R.id.query)).perform(replaceText("ann"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Ann Example")
            assertEquals(listOf("ann"), td.requests("searchContacts").map { it.getString("query") })
            assertEquals(emptyList<String>(), fake.searched)
        }
    }

    @Test
    fun groupNoticeShownBeforeCreate() {
        start()
        ActivityScenario.launch<NewChatActivity>(NewChatActivity.intent(context, "telegram")).use {
            onView(withId(R.id.mode_group)).perform(click())
            shows("This group is not end-to-end encrypted: Telegram keeps group messages on its servers")
            assertEquals(0, td.requests("createNewBasicGroupChat").size)
        }
    }

    @Test
    fun theNewChatScreenStaysOnMessengerByDefault() {
        start()
        ActivityScenario.launch(NewChatActivity::class.java).use {
            onView(withId(R.id.query)).perform(replaceText("Messenger"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Messenger Person")
            assertEquals(listOf("Messenger"), fake.searched)
            assertEquals(0, td.requests("searchContacts").size)
        }
    }
}
