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
        MatrixAccounts.useForTests { _, _, _ -> fake }
        clean()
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

    @Test fun aRemovedAccountGivesItsSlotUp() {
        Accounts.mark(context, "matrix")
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        useFake(FakeEngineApi())
        Engine.logOut(context, "matrix")
        assertFalse(Accounts.isAdded(context, "matrix"))
        assertEquals("logout", fake.calls.first { it == "logout" })
    }

    @Test fun anAccountWhoseServerIsGoneCanBeRemoved() {
        Accounts.mark(context, "matrix")
        val first = MatrixAccounts.session(context, "matrix")
        first.finish(first.begin("http://server"))
        MatrixAccounts.useForTests { _, _, _ -> fake }
        useFake(FakeEngineApi())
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
}
