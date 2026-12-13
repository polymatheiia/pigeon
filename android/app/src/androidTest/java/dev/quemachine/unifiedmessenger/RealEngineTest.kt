package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** The real library on the device, never logged in: nothing is contacted. */
class RealEngineTest {
    @Test
    fun opensClosesAndReopensAnEncryptedDatabase() {
        val dir = File(context.cacheDir, "engine-test").apply { deleteRecursively() }
        val key = ByteArray(32) { it.toByte() }
        try {
            repeat(2) {
                val engine = openRealEngine(dir, key) {}
                assertEquals("[]", engine.chats())
                assertEquals(false, engine.loggedIn())
                assertEquals("", engine.halted())
                engine.close()
            }
            val start = File(dir, "um.db").readBytes().copyOf(15).toString(Charsets.US_ASCII)
            assertFalse(start.startsWith("SQLite format"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
