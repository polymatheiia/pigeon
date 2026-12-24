package dev.polymatheiia.pigeon

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        for (slot in Accounts.slots(NetworkKind.MATRIX)) {
            Accounts.dir(context, slot).deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
    }

    @Test fun fiveSlotsAndOnlyAddedOnesHaveASource() {
        assertEquals(listOf("matrix", "matrix2", "matrix3", "matrix4", "matrix5"), Accounts.slots(NetworkKind.MATRIX))
        assertEquals(0, MatrixAccounts.factories(context).size)
        Accounts.mark(context, "matrix2")
        val source = MatrixAccounts.factories(context).single()({})
        assertEquals("matrix2", source.network)
        assertEquals("Matrix 2", source.label)
        source.close()
    }

    @Test fun aRemovedAccountGivesItsSlotUp() {
        Accounts.mark(context, "matrix")
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        MatrixAccounts.remove(context, "matrix")
        assertFalse(Accounts.isAdded(context, "matrix"))
        assertEquals("logout", fake.calls.first { it == "logout" })
    }
}
