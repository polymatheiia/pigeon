package dev.quemachine.unifiedmessenger

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The real library on the device through the folder bridge: the engine calls the app's folder with local paths, and
 * a second, wiped engine restores from it. No network is contacted; the store holds only what the app puts there.
 */
class BackupRealEngineTest {
    private val key = ByteArray(32) { (it + 9).toByte() }

    private fun engine(name: String): Pair<File, EngineApi> {
        val dir = File(context.cacheDir, "backup-$name").apply { deleteRecursively() }
        return dir to openRealEngine(dir, key) {}
    }

    private fun snapshot(docs: MemoryDocuments) = docs.files.values.map { it.toList() }.sortedBy { it.hashCode() }

    @Test
    fun aBackupIsEncryptedAndARestoreOnAWipedEngineBringsBackWhatItHolds() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        val (dirA, a) = engine("a")
        val (dirB, b) = engine("b")
        try {
            a.linkChat("telegram", "tg-secret-77", false)
            val backupKey = a.backupSetup(folder, "pass phrase one")
            assertEquals(32, backupKey.size)
            val result = JSONObject(a.backupRun(folder, backupKey, """{"pins":"[\"x\"]"}""", "messenger"))
            assertTrue(result.getInt("written") > 0)
            val all = docs.files.values.fold(ByteArray(0)) { acc, bytes -> acc + bytes }.toString(Charsets.ISO_8859_1)
            for (word in listOf("tg-secret-77", "telegram", "pins", "messenger")) assertFalse("a file holds $word", word in all)
            assertFalse(String(backupKey, Charsets.ISO_8859_1) in all)

            // A wiped phone: a wrong passphrase reveals and changes nothing.
            try {
                b.backupRestore(folder, "not the passphrase", "messenger", false)
                fail("expected a refusal")
            } catch (e: Exception) {
                assertTrue(e.message!!.startsWith(BackupWrongPassphrase))
            }
            val restored = JSONObject(b.backupRestore(folder, "pass phrase one", "messenger", false))
            assertEquals("""["x"]""", restored.getJSONObject("extra").getString("pins"))
            assertEquals("[]", b.chats())

            // An empty install that backs up into the existing folder changes nothing in it.
            val before = snapshot(docs)
            val bKey = b.backupSetup(folder, "pass phrase one")
            b.backupRun(folder, bKey, "", "messenger")
            assertEquals(before, snapshot(docs))
        } finally {
            a.close()
            b.close()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun anAccountRestoredLaterNeedsTheKeyNotThePassphrase() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        val (dirA, a) = engine("d")
        val (dirB, b) = engine("e")
        try {
            val backupKey = a.backupSetup(folder, "pass phrase one")
            a.backupRun(folder, backupKey, """{"pins":"[\"y\"]"}""", "whatsapp1")
            try {
                b.backupRestoreWithKey(folder, ByteArray(32), "whatsapp1", true)
                fail("expected a refusal")
            } catch (e: Exception) {
                assertTrue(e.message!!.startsWith(BackupWrongPassphrase))
            }
            val restored = JSONObject(b.backupRestoreWithKey(folder, backupKey, "whatsapp1", true))
            assertEquals("""["y"]""", restored.getJSONObject("extra").getString("pins"))
            // Another scope of the same folder holds nothing for this account.
            assertEquals(0, JSONObject(b.backupRestoreWithKey(folder, backupKey, "instagram", true)).getJSONObject("extra").length())
        } finally {
            a.close()
            b.close()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun aFolderWithOtherFilesIsNeverMadeABackupFolder() {
        val docs = MemoryDocuments()
        val folder = SafFolder(docs)
        File.createTempFile("mine", null, context.cacheDir).apply { writeText("my photos") }.let {
            folder.put("holiday.zip", it.path)
        }
        val (dir, engine) = engine("c")
        try {
            try {
                engine.backupSetup(folder, "pass phrase one")
                fail("expected a refusal")
            } catch (e: Exception) {
                assertTrue(e.message!!.startsWith("folder is not a backup folder"))
            }
            assertEquals(listOf("holiday.zip"), docs.children().keys.toList())
        } finally {
            engine.close()
            dir.deleteRecursively()
        }
    }
}
