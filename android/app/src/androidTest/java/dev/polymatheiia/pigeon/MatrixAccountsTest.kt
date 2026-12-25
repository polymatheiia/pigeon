package dev.polymatheiia.pigeon

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MatrixAccountsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fake = FakeMatrix()

    @Before fun fakeClient() {
        clean()
        MatrixAccounts.useForTests { _, _, _ -> fake }
    }

    @After fun clean() {
        Engine.reset()
        for (slot in Accounts.slots(NetworkKind.MATRIX)) {
            Accounts.dir(context, slot).deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
    }

    @Test fun fiveSlotsAndOnlyAddedOnesHaveASource() {
        assertEquals(listOf("matrix", "matrix2", "matrix3", "matrix4", "matrix5"), Accounts.slots(NetworkKind.MATRIX))
        assertEquals(emptyList<String>(), Accounts.added(context, NetworkKind.MATRIX))
        Accounts.mark(context, "matrix2")
        val source = matrixAccount(context, "matrix2")({})
        assertEquals("matrix2", source.network)
        assertEquals("Matrix", source.label)
        source.close()
    }

    /** Otherwise the next test would get this one's fake client, and the session that was made with it. */
    @Test fun aResetEngineForgetsTheFakeClient() {
        val mine = MatrixAccounts.gateway
        val session = MatrixAccounts.session(context, "matrix2")
        Engine.reset()
        assertNotSame(mine, MatrixAccounts.gateway)
        assertNotSame(session, MatrixAccounts.session(context, "matrix2"))
    }

    @Test fun aRemovedAccountGivesItsSlotUp() {
        useFake(FakeEngineApi())
        MatrixAccounts.useForTests { _, _, _ -> fake }
        Accounts.mark(context, "matrix")
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        Engine.logOut(context, "matrix")
        assertFalse(Accounts.isAdded(context, "matrix"))
        assertEquals("logout", fake.calls.first { it == "logout" })
    }

    @Test fun anAccountWhoseServerIsGoneCanBeRemoved() {
        useFake(FakeEngineApi())
        MatrixAccounts.useForTests { _, _, _ -> fake }
        Accounts.mark(context, "matrix")
        val first = MatrixAccounts.session(context, "matrix")
        first.finish(first.begin("http://server"))
        MatrixAccounts.useForTests { _, _, _ -> fake }
        fake.unreachable = 1000
        assertFalse("not confirmed", Engine.logOut(context, "matrix"))
        assertFalse(Accounts.isAdded(context, "matrix"))
        assertFalse(Accounts.dir(context, "matrix").exists())
    }

    /** The app starts without a network: the account says so, and the owner can tap Reconnect. */
    @Test fun anAccountThatCouldNotBeReachedSaysSo() {
        Accounts.mark(context, "matrix")
        val first = MatrixAccounts.session(context, "matrix")
        first.finish(first.begin("http://server"))
        MatrixAccounts.useForTests { _, _, _ -> fake }
        fake.unreachable = 1000
        val source = matrixAccount(context, "matrix")({})
        try {
            val until = System.currentTimeMillis() + 5000
            while (source.state().stopped == "" && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(source.state().stopped, source.state().stopped != "" && source.state().reconnectable)
            fake.unreachable = 0
            source.reconnect()
            assertEquals(SourceState(), source.state())
        } finally {
            source.close()
        }
    }

    private fun softlyLoggedOut(): MatrixSession {
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        File(Accounts.dir(context, "matrix"), "data").apply { mkdirs() }.resolve("kept").writeText("keys")
        fake.listener.signedOut(true)
        // The old login is closed on another thread. One fake serves both logins here, so a late close would take the new one.
        eventually { assertTrue(session.gateway == null) }
        fake.calls.clear()
        return session
    }

    private val kept get() = File(Accounts.dir(context, "matrix"), "data/kept")

    /** The server only asks for the password again: the same device goes on, on the stores it has. */
    @Test fun signingInAgainAfterASoftLogoutKeepsTheStore() {
        val session = softlyLoggedOut()
        val again = session.begin("elsewhere.example")
        assertTrue("signInAs @me:test DEVICE" in fake.calls)
        assertTrue(kept.isFile)
        session.signIn(again) { again.loginPassword("me", "secret") }
        assertEquals("", session.stoppedReason())
        assertTrue(session.loggedIn && kept.isFile)
    }

    @Test fun anotherUserCannotSignInOverAKeptStore() {
        val session = softlyLoggedOut()
        val login = File(Accounts.dir(context, "matrix"), "session" + Vault.SUFFIX).readBytes()
        val again = session.begin("http://server")
        // The browser can come back with anyone.
        fake.login = fake.login.copy(userID = "@other:test")
        // The SDK saves what it gets as it goes: nothing of this may be kept.
        val failed = assertThrows(IllegalStateException::class.java) {
            session.signIn(again) { again.listener.savedChanged(fake.login) }
        }
        assertEquals(context.getString(R.string.matrix_other_user, "@me:test"), failed.message)
        assertEquals(MatrixSession.SOFT, session.stoppedReason())
        assertTrue(kept.isFile)
        assertTrue(login.contentEquals(File(Accounts.dir(context, "matrix"), "session" + Vault.SUFFIX).readBytes()))
        // A typed name is refused before the server is asked: by name or by whole address.
        for (name in listOf("other", "@me:elsewhere")) assertThrows(IllegalStateException::class.java) { session.checkUser(name) }
        for (name in listOf("me", "Me", "@me:test")) session.checkUser(name)
        // As is what the SDK itself refuses.
        val refused = assertThrows(IllegalStateException::class.java) {
            session.signIn(again) { error("the account in the store doesn't match the account in the constructor") }
        }
        assertEquals(failed.message, refused.message)
    }

    /** A login the server ended for good has nothing worth keeping. */
    @Test fun aHardLogoutStillStartsAfresh() {
        val session = softlyLoggedOut()
        fake.listener.signedOut(false)
        session.begin("http://server")
        assertFalse(kept.exists())
        assertFalse(fake.calls.any { it.startsWith("signInAs") })
    }

    /** Until the kept login is gone on with the account looks signed out: signing in then must not wipe it. */
    @Test fun aKeptLoginIsNotWipedByAnotherSignIn() {
        val first = MatrixAccounts.session(context, "matrix")
        first.finish(first.begin("http://server"))
        MatrixAccounts.useForTests { _, _, _ -> fake }
        val again = MatrixAccounts.session(context, "matrix")
        assertThrows(IllegalStateException::class.java) { again.begin("http://other") }
        assertTrue(again.kept)
    }

    /** A slot of another network has a login of its own in that directory: nothing here may touch it. */
    @Test fun aSlotOfAnotherNetworkIsRefused() {
        val kept = File(Accounts.dir(context, "whatsapp5"), "data/kept")
        try {
            kept.parentFile!!.mkdirs()
            kept.writeText("x")
            for (slot in listOf("whatsapp5", "messenger", "telegram", "", "matrix6")) {
                assertThrows(slot, IllegalArgumentException::class.java) { MatrixAccounts.session(context, slot) }
            }
            for (screen in listOf(MatrixLoginActivity.intent(context, "whatsapp5"), MatrixVerifyActivity.intent(context, "whatsapp5"))) {
                ActivityScenario.launch<Activity>(screen).use { assertEquals(Lifecycle.State.DESTROYED, it.state) }
            }
            assertTrue(kept.isFile)
        } finally {
            kept.parentFile!!.parentFile!!.deleteRecursively()
        }
    }

    /** Any app can start an exported screen, so only the one that takes the browser's answer is. */
    @Test fun onlyTheBrowsersWayBackIsExported() {
        val redirect = Intent(Intent.ACTION_VIEW, Uri.parse(MatrixOAuth.REDIRECT_URI + "?code=1"))
            .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
        val takes = context.packageManager.queryIntentActivities(redirect, 0).map { it.activityInfo.name }
        assertEquals(listOf("dev.polymatheiia.pigeon.MatrixRedirectActivity"), takes)
        for (screen in listOf(MatrixLoginActivity::class.java, MatrixVerifyActivity::class.java)) {
            assertFalse(screen.name, context.packageManager.getActivityInfo(ComponentName(context, screen), 0).exported)
        }
    }

    /** Continue pressed a second time: the first client holds the store that is about to be wiped. */
    @Test fun aSecondSignInClosesTheFirstOnesClient() {
        val made = mutableListOf<FakeMatrix>()
        val session = MatrixSession(context, java.io.File(context.cacheDir, "matrix-twice")) { FakeMatrix().also(made::add) }
        try {
            val first = session.begin("https://server")
            session.begin("https://server")
            org.junit.Assert.assertTrue("close" in made[0].calls)
            org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.finish(first) }
        } finally {
            session.logOut()
        }
    }
}
