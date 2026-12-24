package dev.polymatheiia.pigeon

import android.content.Intent
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The Call button asks which network to call on, as a phone with two SIMs asks which SIM. What each official app is
 * opened with is a best guess, never tried on a phone: the tests pin the guess, not that the app does the right thing.
 */
class CallButtonTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Anna")
        add("c1", "m1", "on messenger", 1000)
        addChat("c2", "Bob")
    }
    private val telegram = FakeSource("telegram", "Telegram").apply {
        addChat("77", "Anna")
        addStored("77", "77:1", "on telegram", 3000)
    }
    private val whatsapp = FakeSource("whatsapp", "WhatsApp").apply {
        addChat("w1", "Anna", phone = "+48 600 100 200")
        addStored("w1", "w-1", "on whatsapp", 2000)
    }
    private val started = mutableListOf<Intent>()
    private val installed = mutableSetOf("org.telegram.messenger", "com.whatsapp", "com.facebook.orca")

    @Before
    fun hooks() {
        CallChoices(context).clear()
        CallTargets.installed = { _, pkg -> pkg in installed }
        ThreadActivity.startLink = { _, intent -> started.add(intent) }
    }

    @After
    fun back() {
        CallChoices(context).clear()
        CallTargets.installed = CallTargets.defaultInstalled
        ThreadActivity.startLink = ThreadActivity.defaultStartLink
        Engine.reset()
    }

    private fun person(vararg others: FakeSource): Intent {
        useFake(fake, *others)
        fake.personOf("messenger", "c1")
        for (other in others) fake.linkChat(other.network, other.chats().single().key.id, false)
        for (other in others) fake.linkChats("messenger", "c1", other.network, other.chats().single().key.id)
        for (other in others) fake.networkChanged(other.network, "[${other.chats().single().toMemberJSON()}]")
        val rows = parsePeopleRows(fake.people())
        return ThreadActivity.personIntent(context, rows.first { it.members.any { m -> m.key == ChatKey("messenger", "c1") } })
    }

    private fun ActivityScenario<ThreadActivity>.callButton(): android.view.View {
        var button: android.view.View? = null
        eventually {
            onActivity { button = it.findViewById<android.view.View>(R.id.call).takeIf { b -> b.visibility == android.view.View.VISIBLE } }
            check(button != null) { "no call button" }
        }
        return button!!
    }

    /** The call button is an icon: what it says is its description. */
    private fun textOfCall(screen: ActivityScenario<ThreadActivity>): String {
        var text = ""
        screen.onActivity { text = it.findViewById<android.view.View>(R.id.call).contentDescription?.toString().orEmpty() }
        return text
    }

    private fun pressCall(screen: ActivityScenario<ThreadActivity>) {
        screen.callButton()
        onView(withId(R.id.call)).perform(click())
    }

    /** Runs [read] on the list of the dialog that is open. */
    private fun <T> onDialog(id: Int, read: (android.view.View) -> T): T {
        var out: T? = null
        onView(withId(id)).inRoot(isDialog()).perform(object : androidx.test.espresso.ViewAction {
            override fun getConstraints() = org.hamcrest.CoreMatchers.any(android.view.View::class.java)
            override fun getDescription() = "read"
            override fun perform(uiController: androidx.test.espresso.UiController, view: android.view.View) { out = read(view) }
        })
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    private fun dialogRows(): List<String> {
        var rows = emptyList<String>()
        eventually {
            rows = onDialog(R.id.call_options) { view ->
                val list = view as ListView
                (0 until list.adapter.count).map { (list.adapter.getView(it, null, list) as TextView).text.toString() }
            }
        }
        return rows
    }

    @Test
    fun theNetworksOfAPersonAreListedNewestActiveFirstAndTheMessengerOneLast() {
        val options = CallTargets.options(
            context,
            listOf(
                Chat(ChatKey("messenger", "c1"), "Anna", "", 1000),
                Chat(ChatKey("whatsapp", "w1"), "Anna", "", 2000, phone = "+48 600 100 200"),
                Chat(ChatKey("telegram", "77"), "Anna", "", 3000),
                Chat(ChatKey("fake", "f"), "Anna", "", 9000),
            ),
            mapOf("messenger" to "Messenger", "whatsapp" to "WhatsApp", "telegram" to "Telegram"),
        )
        assertEquals(listOf("telegram", "whatsapp", "messenger"), options.map { it.network })
        assertEquals(listOf("Telegram", "WhatsApp", "Messenger"), options.map { it.label })
        assertTrue(options.all { it.installed && it.intent != null })
    }

    @Test
    fun bothWhatsAppAccountsAreWhatsAppsApp() {
        val options = CallTargets.options(
            context,
            listOf(Chat(ChatKey("whatsapp1", "a"), "Anna", "", 5, phone = "+1 555"), Chat(ChatKey("whatsapp2", "b"), "Anna", "", 4)),
            mapOf("whatsapp1" to "WhatsApp 1", "whatsapp2" to "WhatsApp 2"),
        )
        assertEquals(listOf("WhatsApp 1", "WhatsApp 2"), options.map { it.label })
        assertEquals(listOf("com.whatsapp", "com.whatsapp"), options.map { it.packageName })
        assertEquals("https://wa.me/1555", options[0].intent!!.dataString)
    }

    @Test
    fun aNetworkWhoseAppIsNotInstalledIsStillListedButHasNoIntent() {
        installed -= "com.whatsapp"
        val options = CallTargets.options(context, listOf(Chat(ChatKey("whatsapp", "w1"), "Anna", "", 5), Chat(ChatKey("telegram", "7"), "Anna", "", 1)), emptyMap())
        assertEquals(listOf("whatsapp", "telegram"), options.map { it.network })
        assertEquals(listOf(false, true), options.map { it.installed })
        assertNull(options[0].intent)
        assertNotNull(options[1].intent)
    }

    // UNVERIFIED guesses: each of these is pinned as written, and has to be tried by hand on the phone.
    @Test
    fun theOfficialAppIntentsAreTheGuessesThatWereWritten() {
        fun intent(chat: Chat) = CallTargets.options(context, listOf(chat), emptyMap()).single().intent!!
        val tg = intent(Chat(ChatKey("telegram", "77"), "Anna", "", 1))
        assertEquals(Intent.ACTION_VIEW, tg.action)
        assertEquals("tg://user?id=77", tg.dataString)
        assertEquals("org.telegram.messenger", tg.`package`)

        val wa = intent(Chat(ChatKey("whatsapp", "w1"), "Anna", "", 1, phone = "+48 600 100 200"))
        assertEquals(Intent.ACTION_VIEW, wa.action)
        assertEquals("https://wa.me/48600100200", wa.dataString)
        assertEquals("com.whatsapp", wa.`package`)

        // Without a number, nothing names the person: the app itself opens.
        val bare = intent(Chat(ChatKey("whatsapp", "w2"), "Anna", "", 1))
        assertEquals(null, bare.data)
        assertEquals("com.whatsapp", bare.`package`)

        // Messenger's and Instagram's chat ids here are not the apps' own ids: the app opens, not the person.
        assertEquals("com.facebook.orca", intent(Chat(ChatKey("messenger", "c1"), "Anna", "", 1)).`package`)
        assertEquals("com.instagram.android", run {
            installed += "com.instagram.android"
            intent(Chat(ChatKey("instagram", "i1"), "Anna", "", 1)).`package`
        })
    }

    @Test
    fun aPersonOnOneNetworkIsNotAskedAndTheAppOpens() {
        useFake(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Anna")).use { screen ->
            pressCall(screen)
            eventually { assertEquals(1, started.size) }
            assertEquals("com.facebook.orca", started.single().`package`)
        }
    }

    @Test
    fun anAppThatIsNotInstalledIsSaidSoWhenItIsTheOnlyNetwork() {
        installed -= "com.facebook.orca"
        useFake(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Anna")).use { screen ->
            pressCall(screen)
            eventually {
                var text = ""
                screen.onActivity { text = it.findViewById<TextView>(R.id.error).text.toString() }
                assertTrue(text, text.contains("Messenger is not installed"))
            }
            assertTrue(started.isEmpty())
        }
    }

    @Test
    fun aPersonOnSeveralNetworksIsAskedWhichOneAndTheChoiceOpensThatApp() {
        installed -= "com.whatsapp"
        ActivityScenario.launch<ThreadActivity>(person(telegram, whatsapp)).use { screen ->
            pressCall(screen)
            assertEquals(listOf("Telegram", "WhatsApp, not installed", "Messenger"), dialogRows())
            // The row of the app that is not there cannot be picked.
            onView(withText("WhatsApp, not installed")).inRoot(isDialog()).perform(click())
            assertTrue(started.isEmpty())
            onView(withText("Telegram")).inRoot(isDialog()).perform(click())
            eventually { assertEquals(1, started.size) }
            assertEquals("tg://user?id=77", started.single().dataString)
            onView(withId(R.id.call_options)).check(doesNotExist())
            // Nothing was remembered: asked again.
            pressCall(screen)
            assertEquals(3, dialogRows().size)
        }
    }

    @Test
    fun rememberingIsOffByDefaultAndWhenChosenSkipsTheQuestionUntilTheOwnerAsksAgain() {
        ActivityScenario.launch<ThreadActivity>(person(telegram, whatsapp)).use { screen ->
            pressCall(screen)
            dialogRows()
            assertFalse("off by default", onDialog(R.id.call_remember) { (it as CheckBox).isChecked })
            onView(withId(R.id.call_remember)).inRoot(isDialog()).perform(click())
            onView(withText("WhatsApp")).inRoot(isDialog()).perform(click())
            eventually { assertEquals("https://wa.me/48600100200", started.single().dataString) }

            // The next press goes straight to WhatsApp; the button says where.
            eventually { assertEquals("Call on WhatsApp", textOfCall(screen)) }
            pressCall(screen)
            eventually { assertEquals(2, started.size) }
            assertEquals("com.whatsapp", started.last().`package`)

            // The thread's menu offers to ask again.
            onView(withId(R.id.more)).perform(click())
            onView(withText("Ask which network to call on")).inRoot(isDialog()).perform(click())
            eventually { assertEquals("Call", textOfCall(screen)) }
            pressCall(screen)
            assertEquals(3, dialogRows().size)
        }
    }

    @Test
    fun aRememberedAppThatIsGoneIsAskedAboutAgain() {
        CallChoices(context).set(fake.personOf("messenger", "c1"), "whatsapp")
        installed -= "com.whatsapp"
        ActivityScenario.launch<ThreadActivity>(person(telegram, whatsapp)).use { screen ->
            pressCall(screen)
            assertEquals(3, dialogRows().size)
        }
    }

    @Test
    fun aGroupHasNoCallButton() {
        fake.addChat("g", "Team", isGroup = true)
        useFake(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "g"), "Team")).use { screen ->
            eventually {
                var shown = true
                screen.onActivity { shown = it.findViewById<android.view.View>(R.id.call).visibility == android.view.View.VISIBLE }
                assertFalse(shown)
            }
            eventually { screen.onActivity { assertEquals("Team", it.findViewById<TextView>(R.id.title).text.toString()) } }
        }
    }
}
