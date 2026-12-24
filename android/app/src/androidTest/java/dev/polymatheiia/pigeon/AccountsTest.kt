package dev.polymatheiia.pigeon

import android.webkit.CookieManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Several accounts of a network: their engines, their names, adding and removing them, and their logins. */
class AccountsTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi().apply { addChat("c1", "Bob"); add("c1", "m1", "hi", 1000) }
    private val fakes = mutableMapOf<String, FakeEngineApi>()

    private fun fake(slot: String) = fakes.getOrPut(slot) { FakeEngineApi().also { it.network = slot } }

    private val others = listOf("messenger2", "messenger3", "whatsapp1", "whatsapp5", "instagram", "instagram2")

    private fun wipe() {
        for (slot in NetworkKind.entries.flatMap(Accounts::slots)) {
            Accounts.dir(context, slot).deleteRecursively()
            File(context.filesDir, "$slot.gone").deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
        Accounts.reset()
    }

    @Before
    fun setUp() {
        Engine.reset()
        wipe()
        BackupSettings(context).clear()
        Engine.open = { _, listener -> messenger.also { it.listener = listener } }
        Engine.messengerFactory = { _, slot -> { emit -> EngineSource.messenger(fake(slot).also { it.listener = emit }, slot) } }
        Engine.whatsAppFactory = { _, slot -> { emit -> whatsAppSource(slot, fake(slot).also { it.listener = emit }) } }
        Engine.instagramFactory = { _, slot -> { emit -> instagramSource(fake(slot).also { it.listener = emit }, slot) } }
    }

    @After
    fun tearDown() {
        Backup.folderFactory = Backup.defaultFolderFactory
        Backup.keyStore(context).delete()
        BackupSettings(context).clear()
        Engine.reset()
        wipe()
    }

    private fun networks() = Engine.inbox(messenger).sources.map { it.network }

    private fun labels() = Engine.inbox(messenger).sources.map { it.label }

    @Test
    fun everyAddedAccountOpensAtStartAndOneThatFailsLeavesTheRest() {
        others.forEach { Accounts.mark(context, it) }
        val make = Engine.whatsAppFactory
        Engine.whatsAppFactory = { c, slot -> if (slot == "whatsapp1") { _ -> error("no engine") } else make(c, slot) }
        openEngine()

        assertEquals((listOf("messenger") + others - "whatsapp1").toSet(), networks().toSet())
    }

    @Test
    fun anAddedAccountOpensNowAndOnce() {
        openEngine()
        Engine.addAccount(context, "messenger2")
        Engine.addAccount(context, "messenger2")
        Engine.addAccount(context, "instagram2")
        Engine.addAccount(context, "messenger")

        assertEquals(listOf("messenger", "messenger2", "instagram2"), networks())
        assertTrue(Accounts.isAdded(context, "messenger2"))
        assertFalse(runCatching { Engine.addAccount(context, "messenger6") }.isSuccess)
    }

    @Test
    fun aLabelSaysTheNumberAndNameOnlyWhileThereAreSeveral() {
        openEngine()
        messenger.accountName = "Jan"
        assertEquals(listOf("Messenger"), labels())
        assertEquals("a name is not asked for when nothing is told apart", 0, messenger.accountNameCalls)

        Engine.addAccount(context, "messenger2")
        Engine.addAccount(context, "instagram2")
        assertEquals(listOf("Messenger 1 Jan", "Messenger 2", "Instagram"), labels())
        fake("messenger2").accountName = "Ola"
        assertEquals("Messenger 2 Ola", labels()[1])
        assertEquals("Messenger 2 Ola", networkLabel("messenger2"))

        Engine.removeAccount(context, "messenger2")
        assertEquals(listOf("Messenger", "Instagram"), labels())
        // The next account of the slot is not called by the last one's name.
        fakes.remove("messenger2")
        Engine.addAccount(context, "messenger2")
        assertEquals("Messenger 2", networkLabel("messenger2"))
    }

    @Test
    fun aCallAndTheRegistryReachAnExtraMessengerAccount() {
        openEngine()
        Engine.addAccount(context, "messenger2")
        fake("messenger2").addChat("c2", "Ola")
        val done = CountDownLatch(1)
        Engine.callFor(context, "messenger2", { it.send("c2", "to two") }) { done.countDown() }

        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("to two"), fake("messenger2").sent)
        assertTrue(messenger.sent.isEmpty())
        // The session's engine keeps who is who for it, as for any other network.
        val (rows, _) = Engine.inbox(messenger).rows(messenger)
        assertTrue(rows.any { it.primary.key == ChatKey("messenger2", "c2") })
    }

    @Test
    fun anAccountNeverLoggedInIsRemovedWithoutAskingItsNetwork() {
        openEngine()
        Engine.addAccount(context, "messenger2")
        val dir = Accounts.dir(context, "messenger2")
        val key = File(context.filesDir, "messenger2.key").apply { writeText("key") }
        LoginProgress.pendingStepFor("messenger2", Step("user_input", "", "", "", "", emptyList(), emptyList()))

        Engine.removeAccount(context, "messenger2")

        assertEquals(listOf("messenger"), networks())
        assertTrue(fake("messenger2").closed)
        assertTrue(fake("messenger2").logOuts.isEmpty())
        assertEquals(listOf("messenger2"), messenger.forgotten)
        assertFalse(dir.exists())
        assertFalse(key.exists())
        assertFalse(Accounts.isAdded(context, "messenger2"))
        assertEquals(null, LoginProgress.pendingStepFor("messenger2"))
        assertFalse(runCatching { Engine.removeAccount(context, "messenger") }.isSuccess)
    }

    @Test
    fun loggingOutOfAnExtraMessengerAccountRemovesItAndKeepsTheSessionsOwn() {
        openEngine()
        Engine.addAccount(context, "messenger2")
        Engine.logOut(context, "messenger2")

        assertEquals(listOf(LOG_OUT), fake("messenger2").logOuts)
        assertTrue(messenger.logOuts.isEmpty())
        assertFalse(Accounts.isAdded(context, "messenger2"))
    }

    @Test
    fun whatALogOutCutShortLeftIsSweptForEverySlot() {
        val gone = listOf("messenger3", "instagram4", "whatsapp5").map { File(context.filesDir, "$it.gone").apply { mkdirs() } }
        // A screen of the test before may have opened the session already: this is a start.
        Engine.reset()
        openEngine()

        assertTrue(gone.none { it.exists() })
    }

    @Test
    fun aRestoredScopeIsOwedUntilItsAccountIsAdded() {
        val settings = BackupSettings(context)
        Backup.keyStore(context).save(ByteArray(32) { 5 })
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
        settings.configure("content://tree/backup", 1)
        Backup.oweScopesWithoutEngine(context, listOf("messenger"))
        assertTrue(settings.owed.containsAll(listOf("messenger2", "messenger5", "instagram2", "whatsapp5")))
        assertFalse("messenger" in settings.owed || settings.owed.any { it.startsWith("telegram") })

        openEngine()
        assertTrue("messenger2" in settings.owed)
        Engine.addAccount(context, "messenger2")
        eventually { assertEquals(listOf("restoreKey:messenger2:false"), fake("messenger2").backupCalls) }
        eventually { assertFalse("messenger2" in settings.owed) }
    }

    @Test
    fun filesOfEveryAccountCanBeHandedOut() {
        for (slot in listOf("messenger2", "instagram5", "whatsapp3")) {
            val file = File(Accounts.dir(context, slot), "media/a.txt").apply { parentFile!!.mkdirs(); writeText("x") }
            assertEquals(listOf(slot, "a.txt"), VaultProvider.uri(context, file, "a.txt", "text/plain").pathSegments)
        }
    }

    @Test
    fun anExtraAccountLooksLikeItsKind() {
        assertTrue(CallTargets.hasApp("messenger2"))
        assertTrue(CallTargets.hasApp("instagram5"))
        assertEquals("M", LookChoices.markLetter("messenger3", "Messenger 3"))
        assertEquals("I", LookChoices.markLetter("instagram2", "Instagram 2"))
        val palette = LookChoices.palette(AppSettings(context), dark = false)
        assertEquals(palette.networkMessenger, ChatRows.colourOf("messenger2", palette))
        assertEquals(palette.networkInstagram, ChatRows.colourOf("instagram2", palette))
    }

    private fun web(slot: String) = fake(slot).also {
        it.loginSteps.add {
            """{"type":"cookies","id":"cookies","instructions":"","url":"http://127.0.0.1:9/","userAgent":"UA","waitForURLPattern":"done","cookies":[{"id":"c","name":"c","domain":"127.0.0.1","required":true}],"fields":[]}"""
        }
    }

    @Test
    fun aWebLoginStartsWithNothingOfAnEarlierOne() {
        web("instagram")
        openEngine()
        Engine.addAccount(context, "instagram")
        ActivityScenario.launch<LoginActivity>(LoginActivity.intent(context, "instagram")).use {
            shows("In this app")
            CookieManager.getInstance().setCookie("http://127.0.0.1/", "c=other")
            onView(withText("In this app")).perform(click())
            eventually { assertEquals(null, CookieManager.getInstance().getCookie("http://127.0.0.1/")) }
        }
    }

    @Test
    fun aWebLoginThatIsOpenIsNotEndedByAnotherAccountsWithoutAWord() {
        web("instagram")
        web("instagram2")
        openEngine()
        Engine.addAccount(context, "instagram")
        Engine.addAccount(context, "instagram2")
        ActivityScenario.launch<LoginActivity>(LoginActivity.intent(context, "instagram")).use { first ->
            shows("In this app")
            onView(withText("In this app")).perform(click())
            eventually { assertTrue(LoginActivity.webOpen) }
            first.onActivity { it.startActivity(LoginActivity.intent(it, "instagram2")) }
            shows("In this app")
            onView(withText("In this app")).perform(click())
            shows(context.getString(R.string.login_ends_other, "Instagram 1"))
            onView(withText("Cancel")).perform(click())
            assertTrue(LoginActivity.webOpen)
            onView(withText("In this app")).perform(click())
            eventually { onView(withText(R.string.login_end_other)).perform(click()) }
        }
    }
}
