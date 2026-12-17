package dev.quemachine.unifiedmessenger

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.File

class DatabaseKeyTest {
    private val dir = File(context.cacheDir, "key-test")
    private val keyFile = File(dir, "db.key")
    private val database = File(dir, "um.db")

    @Before
    fun clean() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun remove() {
        dir.deleteRecursively()
    }

    private fun load() = DatabaseKey.load(keyFile, database)

    @Test
    fun makesOneKeyAndKeepsItWrapped() {
        val key = load()
        assertEquals(32, key.size)
        assertArrayEquals(key, load())
        assertFalse(keyFile.readBytes().asList().windowed(32).any { it == key.asList() })
    }

    @Test
    fun neverMakesANewKeyOverADatabase() {
        database.writeText("something")
        assertThrows(Exception::class.java) { load() }
        assertFalse(keyFile.exists())
    }

    @Test
    fun aKeyThatCannotBeUnwrappedIsAnErrorAndStays() {
        load()
        val broken = keyFile.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        keyFile.writeBytes(broken)
        assertThrows(Exception::class.java) { load() }
        assertArrayEquals(broken, keyFile.readBytes())
    }
}
