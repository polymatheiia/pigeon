package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A backup scope belongs to the account: restored when the account's engine is made, however late that is. */
class BackupAccountScopeTest {
    private val messenger = FakeEngineApi()
    private val whatsapp = FakeEngineApi()
    private val instagram = FakeEngineApi()
    private val settings get() = BackupSettings(context)
    private val key = ByteArray(32) { 5 }

    @Before
    fun setUp() {
        wipeWhatsApp()
        wipeInstagram()
        settings.clear()
        Backup.keyStore(context).save(key)
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
        useFake(messenger)
        Engine.whatsAppFactory = { _, slot -> { emit -> whatsapp.also { it.listener = emit; it.network = slot }.let { whatsAppSource(slot, it) } } }
        Engine.instagramFactory = { _, slot -> { emit -> instagram.also { it.listener = emit; it.network = slot }.let { instagramSource(it, slot) } } }
    }

    @After
    fun tearDown() {
        Backup.folderFactory = Backup.defaultFolderFactory
        Engine.reset()
        settings.clear()
        Backup.keyStore(context).delete()
        wipeWhatsApp()
        wipeInstagram()
    }

    private fun restoredByKey(api: FakeEngineApi, scope: String) =
        eventually { assertEquals(listOf("restoreKey:$scope:false"), api.backupCalls) }

    @Test
    fun anAccountAddedAfterARestoreIsRestoredWithTheKeyWhenItsEngineIsMade() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1", "instagram"))
        Engine.addWhatsApp(context, "whatsapp1")

        restoredByKey(whatsapp, "whatsapp1")
        eventually { assertEquals(setOf("instagram"), settings.owed) }
        // Instagram is still owed: only the account that was made is restored, and once
        assertEquals(emptyList<String>(), instagram.backupCalls)
        Engine.addInstagram(context)
        restoredByKey(instagram, "instagram")
        eventually { assertTrue(settings.owed.isEmpty()) }
    }

    /** A restore on an account that may hold live chats never carries the confirmation that lets it overwrite them. */
    @Test
    fun anOwedRestoreIsNeverConfirmed() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        Engine.addWhatsApp(context, "whatsapp1")
        eventually { assertEquals(1, whatsapp.backupCalls.size) }
        assertTrue(whatsapp.backupCalls.single().endsWith(":false"))
    }

    @Test
    fun anAccountThatIsNotOwedIsLeftAlone() {
        settings.configure("content://tree/backup", 1)
        Engine.addWhatsApp(context, "whatsapp2")
        engineIdle()
        Thread.sleep(300)
        assertEquals(emptyList<String>(), whatsapp.backupCalls)
    }

    @Test
    fun aRestoreThatFailedIsToldOnceAndNotRepeatedAtEveryStart() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        whatsapp.backupFailure = "the folder is gone"
        Engine.addWhatsApp(context, "whatsapp1")
        restoredByKey(whatsapp, "whatsapp1")
        engineIdle()
        assertTrue(settings.owed.isEmpty())
        assertEquals("The whatsapp1 backup was not restored: open Backup and restore again", settings.lastFailure)
    }

    /** A Matrix account's history is on its server and its keys in the key backup: the app's backup has no part of it. */
    @Test
    fun noMatrixAccountIsOwedAScope() {
        assertEquals(emptyList<String>(), Backup.accountScopes.filter { Accounts.kindOf(it) == NetworkKind.MATRIX })
    }

    @Test
    fun stoppingTheBackupForgetsWhatIsOwed() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        settings.clear()
        assertTrue(settings.owed.isEmpty())
    }
}
