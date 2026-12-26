package dev.polymatheiia.pigeon

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

/** A folder in memory, as the system's document provider keeps one. */
class MemoryDocuments : Documents {
    val files = linkedMapOf<String, ByteArray>() // id -> content
    val names = linkedMapOf<String, String>() // id -> display name
    private var next = 0

    /** Fails the write of the file with this name after half of it, as a cut run does. */
    var cutWriteOf: String? = null

    /** How often the folder was listed: each listing is a query to the provider, which may be a slow cloud one. */
    var listings = 0

    override fun children(): Map<String, String> = names.entries.also { listings++ }.associate { it.value to it.key }
    override fun create(name: String): String = "d${next++}".also { names[it] = name; files[it] = ByteArray(0) }
    override fun input(id: String): InputStream = ByteArrayInputStream(files[id] ?: throw FileNotFoundException())
    override fun output(id: String): OutputStream = object : ByteArrayOutputStream() {
        override fun write(b: ByteArray, off: Int, len: Int) {
            super.write(b, off, len)
            if (names[id]?.removeSuffix(".part") == cutWriteOf) throw java.io.IOException("cut")
        }
        override fun close() {
            files[id] = toByteArray()
        }
    }
    override fun delete(id: String) {
        files.remove(id)
        names.remove(id)
    }
    /** Fails, or kills the run at, a rename to this name. */
    var failRenameTo: String? = null
    var dieAtRenameTo: String? = null

    override fun rename(id: String, name: String): String {
        if (name == failRenameTo && names[id]!!.endsWith(".part")) throw java.io.IOException("no rename")
        if (name == dieAtRenameTo && names[id]!!.endsWith(".part")) throw Killed()
        names[id] = name
        return id
    }
}

/** A process that ended: nothing that handles a failure runs for it. */
class Killed : Error()

class BackupStorageTest {
    private fun read(folder: SafFolder, name: String): String {
        val out = File.createTempFile("dst", null, context.cacheDir)
        folder.get(name, out.path)
        return out.readText()
    }

    @Test
    fun aRenameThatFailsKeepsTheLastGoodFile() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        folder.put("a.um", local("old").path)
        docs.failRenameTo = "a.um"
        assertTrue(runCatching { folder.put("a.um", local("new").path) }.isFailure)
        assertEquals("a.um", folder.list())
        assertEquals("old", read(folder, "a.um"))
    }

    @Test
    fun aRunKilledWhileReplacingAFileLeavesItReadableAndTheNextPutTidies() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        folder.put("a.um", local("old").path)
        docs.dieAtRenameTo = "a.um"
        assertTrue(runCatching { folder.put("a.um", local("new").path) }.exceptionOrNull() is Killed)
        docs.dieAtRenameTo = null
        assertEquals("a.um", folder.list())
        assertEquals("old", read(folder, "a.um"))
        folder.put("a.um", local("newer").path)
        assertEquals("newer", read(folder, "a.um"))
        assertEquals(1, docs.names.size)
        docs.dieAtRenameTo = "a.um"
        runCatching { folder.put("a.um", local("x").path) }
        folder.delete("a.um")
        assertEquals("", folder.list())
    }

    private fun local(content: String) = File.createTempFile("src", null, context.cacheDir).apply { writeText(content) }

    @Test
    fun aFileIsPutWithOneListingOfTheFolder() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        folder.put("a.um", local("one").path)
        docs.listings = 0
        folder.put("a.um", local("two").path)
        assertEquals(1, docs.listings)
        assertEquals("a.um", folder.list())
    }

    @Test
    fun aFileIsWrittenWholeAndReplaced() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        folder.put("a.um", local("one").path)
        folder.put("a.um", local("two").path)
        assertEquals("a.um", folder.list())
        val out = File.createTempFile("dst", null, context.cacheDir)
        folder.get("a.um", out.path)
        assertEquals("two", out.readText())
        assertEquals(1, docs.names.size)
    }

    @Test
    fun aCutWriteLeavesTheOldFileAndNoPartInTheListing() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        folder.put("a.um", local("old").path)
        docs.cutWriteOf = "a.um"
        try {
            folder.put("a.um", local("new content").path)
            fail("expected a failure")
        } catch (_: java.io.IOException) {
        }
        assertEquals("a.um", folder.list())
        val out = File.createTempFile("dst", null, context.cacheDir)
        folder.get("a.um", out.path)
        assertEquals("old", out.readText())
        assertTrue(docs.names.values.none { it.endsWith(".part") })
    }

    @Test
    fun aPartLeftByAKilledRunIsNotListedAndIsReplaced() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        docs.create("b.um.part")
        assertEquals("", folder.list())
        folder.put("b.um", local("x").path)
        assertEquals("b.um", folder.list())
        assertEquals(1, docs.names.size)
    }

    @Test
    fun deleteIgnoresAMissingFileAndNamesAreChecked() {
        val folder = SafFolder(MemoryDocuments())
        folder.delete("nothing.um")
        for (bad in listOf("", "a/b", "x.part")) {
            try {
                folder.put(bad, local("x").path)
                fail("accepted $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            folder.get("missing.um", File(context.cacheDir, "z").path)
            fail("expected a failure")
        } catch (_: FileNotFoundException) {
        }
    }

    @Test
    fun theKeyIsKeptWrappedAndComesBack() {
        val file = File(context.filesDir, "test-backup.key").apply { delete() }
        val store = BackupKey(file, "test-backup-wrapper")
        assertNull(store.load())
        val key = ByteArray(32) { (it * 3).toByte() }
        store.save(key)
        assertArrayEquals(key, store.load())
        val raw = file.readBytes()
        assertFalse(raw.toList().windowed(8).any { w -> key.toList().windowed(8).any { it == w } })
        store.delete()
        assertNull(store.load())
    }

    @Test
    fun staleAfterThreeDaysWithoutABackup() {
        val prefs = context.getSharedPreferences("backup-test", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val settings = BackupSettings(prefs)
        assertFalse(settings.stale(10 * STALE_AFTER_MS))
        settings.configure("content://folder", 1000)
        assertFalse(settings.stale(1000 + STALE_AFTER_MS))
        assertTrue(settings.stale(1001 + STALE_AFTER_MS))
        settings.succeeded(5000)
        assertFalse(settings.stale(5000 + STALE_AFTER_MS))
        assertTrue(settings.stale(5001 + STALE_AFTER_MS))
        settings.failed("IOException")
        assertEquals("IOException", settings.lastFailure)
        assertEquals(5000, settings.lastOkMS)
        settings.clear()
        assertFalse(settings.configured)
    }
}
