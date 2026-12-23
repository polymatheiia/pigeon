package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** The real library on the device, never logged in: nothing is contacted. */
class RealEngineTest {
    /** The app tells a group that may exist by this start of the engine's message: the two must not drift apart. */
    @Test
    fun theGroupMarkerIsTheEnginesOwn() {
        val engines = Class.forName("dev.polymatheiia.pigeon.mobile.Mobile").getField("GroupMaybeCreated").get(null)
        assertEquals(engines, GROUP_MAYBE_CREATED)
        assertEquals(true, IllegalStateException("$engines the group may exist").groupMaybeCreated())
    }

    @Test
    fun opensClosesAndReopensAnEncryptedDatabase() {
        val dir = File(context.cacheDir, "engine-test").apply { deleteRecursively() }
        val key = ByteArray(32) { it.toByte() }
        try {
            repeat(2) {
                val engine = openRealEngine(dir, key, key) {}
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

    /** The parsers read what the real engine sends, not what the fake invents. */
    @Test
    fun thePeopleAndReplyTargetsTheEngineSendsParse() {
        val dir = File(context.cacheDir, "engine-people-test").apply { deleteRecursively() }
        try {
            val engine = openRealEngine(dir, ByteArray(32) { it.toByte() }, ByteArray(32) { it.toByte() }) {}
            val external = """[{"network":"telegram","chatID":"t1","name":"Anna","preview":"hi","lastActivityMS":1000}]"""
            engine.networkChanged("telegram", external)
            val rows = parsePeopleRows(engine.people())
            assertEquals(ChatKey("telegram", "t1"), rows.single().picture)
            val targets = parseReplyTargets(engine.replyTargets(engine.personOf("telegram", "t1")))
            assertEquals(ChatKey("telegram", "t1"), targets.default)
            engine.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
