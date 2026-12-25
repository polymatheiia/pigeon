package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Groups, disappearing messages and security codes. */
class SimplexGroupsTest {
    @get:Rule val permission = notifications()

    private val dir = File(context.cacheDir, "simplex-groups-test")
    private val events = CopyOnWriteArrayList<SourceEvent>()
    private val core = FakeSx()
    private val bob = SxFixtures.direct(3, "bob")
    private val club = SxFixtures.group(1, "Club")
    private lateinit var session: SimplexSession
    private lateinit var source: SimplexSource

    @Before
    fun start() {
        dir.deleteRecursively()
        dir.mkdirs()
        File(dir, "conditions").writeText("done")
        core.on("/_get chats") { SxFixtures.chats(bob to null, club to null) }
        session = SimplexSession("simplex", dir, { core }, {})
        source = SimplexSource(session, context)
        source.emit = { events += parseEvent(it) }
        session.start()
        session.idle()
    }

    @After
    fun close() {
        source.close()
        Engine.reset()
        dir.deleteRecursively()
    }

    private fun emit(event: JSONObject) {
        core.emit(event)
        session.idle()
    }

    private fun chat(id: String) = source.chats().first { it.key.id == id }

    private fun update(type: String, group: JSONObject) = JSONObject().put("type", type).put("groupInfo", group.getJSONObject("groupInfo"))

    @Test
    fun aGroupMessageSaysWhoWroteIt() {
        core.on("/_get chat #1") { SxFixtures.page(club, SxFixtures.item(2, "hi all", member = "Carol")) }
        assertEquals("Carol", source.messages("#1", 0).single().senderName)
        core.on("/_send #1") { SxFixtures.newItems(club, SxFixtures.item(3, "hi", sent = true, member = "")) }
        assertEquals("#1/3", source.send("#1", "hi"))
    }

    @Test
    fun anInvitationIsARequestThatJoinsOrGoes() {
        emit(update("receivedGroupInvitation", SxFixtures.group(2, "Chess", "invited")).put("contact", SxFixtures.contact(3, "bob")))
        assertEquals("Chess" to true, chat("#2").let { it.name to it.request })
        assertEquals("bob", chat("@3").name)
        source.acceptRequest("#2")
        assertEquals(listOf("/_join #2"), core.sent("/_join"))
        assertEquals(false, chat("#2").request)
        emit(update("receivedGroupInvitation", SxFixtures.group(4, "Spam", "invited")))
        source.deleteRequest("#4")
        assertEquals(listOf("/_delete #4 full notify=off"), core.sent("/_delete #"))
    }

    @Test
    fun messagesThatGoWithTheirWriterLeaveTheThreadAndTheList() {
        emit(SxFixtures.newItems(club, SxFixtures.item(5, "spam", member = "eve")))
        assertEquals("spam", chat("#1").preview)
        core.on("/_get chat #1 count=1") { SxFixtures.page(club) }
        events.clear()
        emit(
            JSONObject().put("type", "groupChatItemsDeleted").put("groupInfo", club.getJSONObject("groupInfo"))
                .put("chatItemIDs", JSONArray().put(5)).put("byUser", false),
        )
        assertEquals("", chat("#1").preview)
        assertTrue(events.any { it.type == "message" && it.key.id == "#1" && it.messageID == "#1/5" })
    }

    @Test
    fun aGroupThatWasLeftTakesNothing() {
        core.on("/_leave") { update("leftMemberUser", SxFixtures.group(1, "Club", "left")) }
        source.leaveGroup("#1")
        assertEquals(listOf("/_leave #1"), core.sent("/_leave"))
        assertThrows(IllegalStateException::class.java) { source.send("#1", "still here?") }
    }

    @Test
    fun theTimerIsSetAndShownOnceBothAllowIt() {
        fun updated(ttl: Int) = JSONObject().put("type", "contactPrefsUpdated").put(
            "toContact",
            SxFixtures.contact(3, "bob").put("userPreferences", JSONObject().put("timedMessages", JSONObject().put("allow", "yes")))
                .put(
                    "mergedPreferences",
                    JSONObject().put(
                        "timedMessages",
                        JSONObject().put("enabled", JSONObject().put("forUser", true).put("forContact", true))
                            .put("userPreference", JSONObject().put("preference", JSONObject().put("ttl", ttl))),
                    ),
                ),
        )
        core.on("/_set prefs") { updated(3600) }
        source.setTimer("@3", 3600)
        assertEquals(3600, source.timer("@3"))
        val sent = JSONObject(core.sent("/_set prefs @3 ").single().removePrefix("/_set prefs @3 "))
        assertEquals(3600, sent.getJSONObject("timedMessages").getInt("ttl"))
        source.setTimer("@3", 0)
        assertEquals("no", JSONObject(core.sent("/_set prefs @3 ").last().removePrefix("/_set prefs @3 ")).getJSONObject("timedMessages").getString("allow"))
        assertThrows(IllegalArgumentException::class.java) { source.setTimer("#1", 60) }
    }

    @Test
    fun aCodeIsMarkedVerifiedAndAChangeIsNews() {
        core.on("/_get code @3") {
            JSONObject().put("type", "contactCode").put("contact", SxFixtures.contact(3, "bob")).put("connectionCode", "1234567890")
        }
        core.on("/_verify code") { SxFixtures.result("connectionVerified") }
        assertEquals("1234567890", source.securityCode("@3").code)
        assertEquals(true, source.setVerified("@3", "1234567890"))
        source.setVerified("@3", null)
        assertEquals(listOf("/_verify code @3 1234567890", "/_verify code @3"), core.sent("/_verify"))
        events.clear()
        val line = SxFixtures.item(12, "security code changed").put(
            "content",
            JSONObject().put("type", "rcvConnEvent").put("rcvConnEvent", JSONObject().put("type", "verificationCodeReset")),
        )
        emit(SxFixtures.newItems(bob, line))
        assertEquals(true, events.single { it.type == "message" }.notify)
    }

    @Test
    fun theThreadMenusOfferWhatTheChatHas() {
        wipeAccounts(NetworkKind.SIMPLEX)
        Engine.reset()
        Engine.open = { _, listener -> FakeEngineApi().also { it.listener = listener } }
        Simplex.testCore = { core }
        Accounts.mark(context, "simplex")
        File(Accounts.dir(context, "simplex"), "conditions").writeText("done")
        core.on("/_get chat @3") { SxFixtures.page(bob, SxFixtures.item(2, "hi")) }
        core.on("/_get chat #1") { SxFixtures.page(club, SxFixtures.item(2, "hi", member = "Carol")) }
        core.on("/_get code @3") {
            JSONObject().put("type", "contactCode").put("contact", SxFixtures.contact(3, "bob")).put("connectionCode", "1234567890")
        }
        try {
            // A thread is reached from the list, so the chats are read by then.
            openEngine()
            eventually { assertEquals(2, core.sent("/_get chats").size) }
            ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("simplex", "@3"), "bob")).use {
                eventually { onView(withId(R.id.more)).perform(click()) }
                eventually { onView(withText(R.string.sx_verify)).inRoot(isDialog()).perform(click()) }
                eventually { onView(withText(containsString("12345 67890"))).inRoot(isDialog()).check(matches(isDisplayed())) }
            }
            ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("simplex", "#1"), "Club")).use {
                eventually { onView(withId(R.id.more)).perform(click()) }
                eventually { onView(withText(R.string.sx_leave)).inRoot(isDialog()).check(matches(isDisplayed())) }
            }
        } finally {
            Engine.reset()
            wipeAccounts(NetworkKind.SIMPLEX)
            Simplex.testCore = null
        }
    }
}
