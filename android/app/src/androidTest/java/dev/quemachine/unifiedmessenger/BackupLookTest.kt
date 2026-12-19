package dev.quemachine.unifiedmessenger

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The look settings ride along in the backup through the extras hooks, with no change to the store. */
class BackupLookTest {
    @get:Rule val permission = notifications()

    private val backup get() = BackupSettings(context)

    @Before
    fun setUp() {
        Backup.folderFactory = Backup.defaultFolderFactory
        AppSettings(context).clear()
        backup.clear()
        Backup.keyStore(context).delete()
        Backup.extras = Backup.defaultExtras
        Backup.restoreExtras = Backup.defaultRestoreExtras
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
    }

    @After
    fun tearDown() {
        AppSettings(context).clear()
        backup.clear()
        Backup.keyStore(context).delete()
        TestHooks.resetAll()
        Backup.unschedule(context)
        Engine.reset()
    }

    @Test
    fun aBackupRunCarriesTheLookAndARestoreTakesItBack() {
        AppSettings(context).apply { theme = ThemeChoice.DARK; bubbleRadiusDp = 4 }
        backup.configure("content://tree/backup", 1)
        Backup.keyStore(context).save(ByteArray(32) { 5 })
        var passed = ""
        Engine.reset()
        Engine.open = { _, _ -> FakeEngineApiSpy { passed = it } }
        val done = CountDownLatch(1)
        var note: String? = "unset"
        Thread { note = Backup.runNow(context); done.countDown() }.start()
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertNull(note)
        val extras = JSONObject(passed).let { j -> j.keys().asSequence().associateWith { j.getString(it) } }
        assertTrue(extras.containsKey(AppSettings.BACKUP_KEY))

        AppSettings(context).clear()
        Backup.restoreExtras(context, extras)
        assertEquals(ThemeChoice.DARK, AppSettings(context).theme)
        assertEquals(4, AppSettings(context).bubbleRadiusDp)
    }
}
