package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What a restore could not take for want of an account is restored on the owner's word, once the account is there. */
class BackupAccountScopeTest {
    private val messenger = FakeEngineApi()
    private val whatsapp = FakeEngineApi()
    private val instagram = FakeEngineApi()
    private val settings get() = BackupSettings(context)
    private val key = ByteArray(32) { 5 }

    @Before
    fun setUp() {
        wipeAccounts(NetworkKind.WHATSAPP)
        wipeAccounts(NetworkKind.INSTAGRAM)
        settings.clear()
        Backup.keyStore(context).save(key)
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
        useAccounts(messenger)
        useFactories { if (Accounts.kindOf(it) == NetworkKind.WHATSAPP) whatsapp else instagram }
    }

    @After
    fun tearDown() {
        Backup.folderFactory = Backup.defaultFolderFactory
        Engine.reset()
        settings.clear()
        Backup.keyStore(context).delete()
        wipeAccounts(NetworkKind.WHATSAPP)
        wipeAccounts(NetworkKind.INSTAGRAM)
    }

    private fun engineOf(slot: String): EngineBackup {
        var found: Result<EngineBackup>? = null
        Engine.read(context, { api -> Backup.engines(api).first { it.first == slot }.second }) { found = it }
        eventually { checkNotNull(found) }
        return found!!.getOrThrow()
    }

    /** The slot names the scope, and another account may have taken the slot: only the owner can tell. */
    @Test
    fun addingAnOwedAccountRestoresNothing() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        Engine.addWhatsApp(context, "whatsapp1")
        engineIdle()
        Thread.sleep(300)

        assertEquals(emptyList<String>(), whatsapp.backupCalls)
        assertEquals(setOf("whatsapp1"), settings.owed)
    }

    @Test
    fun theOwnersRestoreTakesTheAccountsScopeAndPaysIt() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1", "instagram"))
        Engine.addWhatsApp(context, "whatsapp1")
        val engine = engineOf("whatsapp1")

        assertNotNull(Backup.restoreOwed(context, "whatsapp1", engine))
        assertEquals(listOf("restoreKey:whatsapp1:true"), whatsapp.backupCalls)
        assertEquals(setOf("instagram"), settings.owed)
        assertNull("not owed any more", Backup.restoreOwed(context, "whatsapp1", engine))
    }

    @Test
    fun aRestoreThatFailedStaysOwed() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        Engine.addWhatsApp(context, "whatsapp1")
        whatsapp.backupFailure = "the folder is gone"

        assertTrue(runCatching { Backup.restoreOwed(context, "whatsapp1", engineOf("whatsapp1")) }.isFailure)
        assertEquals(setOf("whatsapp1"), settings.owed)
    }

    @Test
    fun aRunWritesNothingForAnOwedAccount() {
        settings.configure("content://tree/backup", 1)
        settings.owe(setOf("whatsapp1"))
        Engine.addWhatsApp(context, "whatsapp1")
        var out: String? = "unset"
        Thread { out = Backup.runNow(context) }.apply { start(); join(60_000) }

        assertNull(out)
        assertEquals(emptyList<String>(), whatsapp.backupCalls)
        assertEquals(listOf("run:messenger"), messenger.backupCalls)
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
