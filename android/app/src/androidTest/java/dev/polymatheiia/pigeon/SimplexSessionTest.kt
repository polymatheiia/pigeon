package dev.polymatheiia.pigeon

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** How an account starts, makes its profile and stops. */
class SimplexSessionTest {
    private val dir = File(context.cacheDir, "simplex-session-test")
    private val events = CopyOnWriteArrayList<String>()
    private val sessions = mutableListOf<SimplexSession>()

    @Before
    fun clean() {
        dir.deleteRecursively()
    }

    @After
    fun close() {
        sessions.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun session(open: () -> SxTransport) =
        SimplexSession("simplex", dir, open) { events += it }.also { sessions += it; it.start(); it.idle() }

    private fun SimplexSession.make(name: String) {
        createProfile(name)
        idle()
    }

    /** The account is removed while the database still opens, longer than closing waits. */
    @Test
    fun aCoreThatOpensAfterTheAccountWasClosedIsClosedAtOnce() {
        val opening = java.util.concurrent.CountDownLatch(1)
        val opened = java.util.concurrent.CountDownLatch(1)
        val core = FakeSx()
        val session = SimplexSession("simplex", java.io.File(context.filesDir, "simplex-late"), {
            opened.countDown()
            opening.await()
            core
        }, {})
        session.start()
        opened.await()
        session.close()
        opening.countDown()
        eventually { assertTrue(core.closed) }
        assertEquals(emptyList<String>(), core.commands.toList())
    }

    @Test
    fun withoutAProfileNothingIsStarted() {
        val core = FakeSx(user = false)
        val session = session { core }
        assertEquals(SxPhase.NEEDS_PROFILE, session.state.phase)
        assertEquals(listOf("/u"), core.commands.toList())
    }

    @Test
    fun aNewProfileAcceptsTheConditionsBeforeItConnects() {
        val core = FakeSx(user = false)
        val session = session { core }
        session.make(" Vera ")
        assertEquals(SxPhase.READY, session.state.phase)
        assertEquals("Vera", session.state.name)
        assertEquals("/_create user {\"profile\":{\"displayName\":\"Vera\",\"fullName\":\"\"},\"pastTimestamp\":false}", core.sent("/_create user")[0])
        val order = listOf("/_create user", "/set file paths", "/_files_encrypt on", "/_network {", "/_operators", "/_accept_conditions 2 1,2", "/_start main=on", "/_set receipts contacts 1 on")
        val at = order.map { wanted -> core.commands.indexOfFirst { it.startsWith(wanted) } }
        assertEquals(order.toString(), at.sorted(), at)
        assertTrue(at.first() >= 0)
    }

    @Test
    fun aProfileThatIsThereIsStartedAgainWithoutAsking() {
        val first = FakeSx(user = false)
        session { first }.apply { make("Vera"); close() }
        val core = FakeSx()
        val session = session { core }
        assertEquals(SxPhase.READY, session.state.phase)
        // Accepted once, and told to the core once.
        assertEquals(emptyList<String>(), core.sent("/_accept_conditions"))
        assertEquals(1, core.sent("/_start main=on").size)
    }

    @Test
    fun aNameIsNeededAndARefusalIsSaid() {
        val core = FakeSx(user = false)
        val session = session { core }
        session.make("  ")
        assertEquals("Enter a name", session.state.error)
        core.fail("/_create user", "duplicateName")
        session.make("Vera")
        assertEquals("That name is already used.", session.state.error)
        assertEquals(SxPhase.NEEDS_PROFILE, session.state.phase)
    }

    @Test
    fun torIsTheOnlyNetworkSettingChanged() {
        val core = FakeSx(user = false)
        val session = session { core }
        session.make("Vera")
        fun config() = JSONObject(core.sent("/_network {").last().removePrefix("/_network "))
        assertEquals(false, config().has("socksProxy"))
        assertEquals("never", config().getString("smpProxyMode"))
        session.setTor(true)
        assertEquals(":9050" to "always", config().getString("socksProxy") to config().getString("socksMode"))
        assertEquals("onionViaSocks", config().getString("hostMode"))
    }

    @Test
    fun aDatabaseThatDoesNotOpenStopsAndStaysAsItIs() {
        dir.mkdirs()
        val database = File(dir, "sx_chat.db").apply { writeText("not to be touched") }
        val session = session { throw SxOpenError("errorNotADatabase") }
        assertEquals(SxPhase.STOPPED to SX_OPEN, session.state.phase to session.state.stopped)
        assertEquals("not to be touched", database.readText())
        val newer = session { throw SxOpenError("errorMigration") }
        assertEquals(SX_NEWER, newer.state.stopped)
    }

    @Test
    fun theSameProfileElsewhereStopsTheAccountUntilTheOwnerSays() {
        val cores = mutableListOf<FakeSx>()
        val session = session { FakeSx().also { cores += it } }
        session.make("Vera")
        cores[0].emit(SxFixtures.result("contactAnotherClient"))
        session.idle()
        assertEquals(SxPhase.STOPPED to SX_ANOTHER_CLIENT, session.state.phase to session.state.stopped)
        assertTrue(cores[0].closed)
        assertEquals(1, cores[0].sent("/_stop").size)
        // A new start of the app keeps it stopped, and opens nothing.
        session.close()
        val again = session { FakeSx().also { cores += it } }
        assertEquals(SxPhase.STOPPED, again.state.phase)
        assertEquals(1, cores.size)
        again.startAgain()
        again.idle()
        assertEquals(SxPhase.READY, again.state.phase)
        assertTrue(events.any { JSONObject(it).getString("status") == "ready" })
    }

    @Test
    fun theAddressIsAskedForAndMadeOnlyWhenWanted() {
        val core = FakeSx()
        val session = session { core }
        session.make("Vera")
        core.fail("/_show_address", "userContactLinkNotFound")
        assertEquals("", session.address(false))
        core.on("/_address") { SxFixtures.result("userContactLinkCreated") }
        assertEquals("scrubbed", session.address(true))
    }

    @Test
    fun aLinkIsLookedAtBeforeItIsUsed() {
        val core = FakeSx()
        val session = session { core }
        session.make("Vera")
        core.on("/_connect plan") { SxFixtures.result("connectionPlan") }
        core.on("/_connect 1 ") { SxFixtures.result("sentInvitation") }
        val plan = session.plan(" simplex:/contact#abc \n")
        assertEquals(Triple("contactAddress", "ok", "testalice"), Triple(plan.kind, plan.status, plan.name))
        session.connect(plan)
        assertEquals("/_connect 1 scrubbed scrubbed", core.commands.last())
    }
}
