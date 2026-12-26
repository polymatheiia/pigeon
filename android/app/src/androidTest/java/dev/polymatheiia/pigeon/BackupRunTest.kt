package dev.polymatheiia.pigeon

import android.app.NotificationManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BackupRunTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()
    private val settings get() = BackupSettings(context)
    private var now = 1_000_000L

    @Before
    fun setUp() {
        useFake(fake)
        settings.clear()
        Backup.keyStore(context).delete()
        Backup.clock = { now }
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
        Backup.extras = { emptyMap() }
    }

    @After
    fun tearDown() {
        settings.clear()
        Backup.keyStore(context).delete()
        TestHooks.resetAll()
        Backup.unschedule(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        Engine.reset()
    }

    private fun configure() {
        settings.configure("content://tree/backup", now)
        Backup.keyStore(context).save(ByteArray(32) { 5 })
    }

    /** Runs off the main thread, as a job does. */
    private fun run(): String? {
        var out: String? = "unset"
        val done = CountDownLatch(1)
        Thread {
            out = Backup.runNow(context)
            done.countDown()
        }.start()
        assertTrue(done.await(20, TimeUnit.SECONDS))
        return out
    }

    @Test
    fun aStopThatComesBeforeTheEnginesStartIsNotLost() {
        configure()
        Backup.extras = { Backup.stop(); emptyMap() }
        assertEquals(Backup.STOPPED, run())
        assertEquals(emptyList<String>(), fake.backupCalls)
    }

    @Test
    fun aRunBacksUpTheEngineAndRecordsWhen() {
        configure()
        now += 10
        assertNull(run())
        assertEquals(listOf("run:messenger"), fake.backupCalls)
        assertEquals(now, settings.lastOkMS)
    }

    @Test
    fun messagesThatDisappearAreLeftOutUnlessTheOwnerAsks() {
        configure()
        assertNull(run())
        assertEquals(false, fake.backupDisappearing)
        settings.keepDisappearing = true
        assertNull(run())
        assertEquals(true, fake.backupDisappearing)
        settings.clear()
        assertEquals(false, settings.keepDisappearing)
    }

    @Test
    fun aFailureIsNotedWithoutItsText() {
        configure()
        fake.backupFailure = "disk full for secret-chat-name"
        now += 10
        assertEquals("IllegalStateException", run())
        assertEquals(0, settings.lastOkMS)
        assertEquals("IllegalStateException", settings.lastFailure)
    }

    @Test
    fun aFolderThatCannotBeOpenedIsAFailureNotACrash() {
        configure()
        Backup.folderFactory = { _, _ -> throw SecurityException("tree permission revoked for secret-folder") }
        assertEquals("SecurityException", run())
        assertEquals("SecurityException", settings.lastFailure)
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
        Backup.extras = { throw IllegalStateException("bad extra") }
        assertEquals("IllegalStateException", run())
    }

    @Test
    fun aSecondRunWhileOneIsGoingIsRefusedNotQueued() {
        configure()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        Backup.extras = { inside.countDown(); release.await(20, TimeUnit.SECONDS); emptyMap() }
        var first: String? = "unset"
        val done = CountDownLatch(1)
        Thread { first = Backup.runNow(context); done.countDown() }.start()
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        val began = System.nanoTime()
        assertEquals(Backup.ALREADY_RUNNING, Backup.runNow(context))
        assertTrue("the second run waited", System.nanoTime() - began < 2_000_000_000L)
        release.countDown()
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertNull(first)
        assertEquals(listOf("run:messenger"), fake.backupCalls)
    }

    @Test
    fun withoutAKeyNothingRuns() {
        settings.configure("content://tree/backup", now)
        assertEquals("key missing", run())
        assertEquals(emptyList<String>(), fake.backupCalls)
    }

    @Test
    fun theAppsOwnDataIsPassedOn() {
        configure()
        var passed = ""
        Backup.extras = { mapOf("note" to "value") }
        Engine.reset()
        Engine.open = { _, _ -> FakeEngineApiSpy { passed = it } }
        assertNull(run())
        assertEquals("""{"note":"value"}""", passed)
    }

    @Test
    fun aRunTheSystemStopsStopsInTheEngineAndTheNextEngineIsNotStarted() {
        configure()
        val started = CountDownLatch(1)
        val cancelled = java.util.concurrent.atomic.AtomicInteger()
        val release = CountDownLatch(1)
        val api = object : EngineApi by FakeEngineApi() {
            override fun backupRun(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, extra: String, scope: String): String {
                started.countDown()
                // The engine's run ends only when it is told to: the job stop is the only way out.
                if (!release.await(20, TimeUnit.SECONDS)) return "{}"
                throw IllegalStateException("context canceled")
            }

            override fun backupCancel() {
                cancelled.incrementAndGet()
                release.countDown()
            }
        }
        Engine.open = { _, _ -> api }
        var out: String? = "unset"
        val done = CountDownLatch(1)
        Thread {
            out = Backup.runNow(context)
            done.countDown()
        }.start()
        assertTrue(started.await(10, TimeUnit.SECONDS))
        Backup.stop()
        assertTrue("a stopped run ends", done.await(10, TimeUnit.SECONDS))
        assertEquals(1, cancelled.get())
        assertEquals("stopped", out)
        assertEquals("stopped", settings.lastFailure)
        // Nothing running: a stop does nothing.
        Backup.stop()
        assertEquals(1, cancelled.get())
    }

    @Test
    fun aRunThatOutlastsTheWaitIsCancelledInTheEngineAndNotLeftGoing() {
        configure()
        val cancelled = java.util.concurrent.atomic.AtomicInteger()
        val release = CountDownLatch(1)
        val api = object : EngineApi by FakeEngineApi() {
            override fun backupRun(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, extra: String, scope: String): String {
                if (!release.await(20, TimeUnit.SECONDS)) return "{}"
                throw IllegalStateException("context canceled")
            }

            override fun backupCancel() {
                cancelled.incrementAndGet()
                release.countDown()
            }
        }
        Engine.open = { _, _ -> api }
        Backup.waitMS = 300
        assertEquals("stopped", run())
        assertEquals("the engine was told to stop when the wait ended", 1, cancelled.get())
        assertEquals("stopped", settings.lastFailure)
    }

    @Test
    fun anOwedScopeIsRestoredWithTheKeyOncePaidAndNeverOverAnAccountThatHasChats() {
        configure()
        settings.owe(setOf("whatsapp1", "instagram"))
        val calls = mutableListOf<String>()
        val engine = object : EngineBackup {
            override fun backupRestoreWithKey(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, scope: String, confirm: Boolean): String {
                calls += "$scope:$confirm:${key.size}"
                if (scope == "instagram") throw IllegalStateException(BackupNeedsConfirm)
                return "{}"
            }
        }
        assertTrue(Backup.restoreOwed(context, "whatsapp1", engine))
        assertFalse("not owed any more", Backup.restoreOwed(context, "whatsapp1", engine))
        assertFalse("the engine refused: not restored, and the owner is told", Backup.restoreOwed(context, "instagram", engine))
        assertFalse("paid after the one attempt", Backup.restoreOwed(context, "instagram", engine))
        assertFalse("a scope not owed is left alone", Backup.restoreOwed(context, "whatsapp2", engine))
        assertEquals(listOf("whatsapp1:false:32", "instagram:false:32"), calls)
        assertEquals(emptySet<String>(), settings.owed)
        assertTrue(settings.lastFailure.contains("instagram"))
    }

    @Test
    fun threeDaysWithoutABackupPostsAnAnnouncementAndABackupTakesItBack() {
        configure()
        val manager = context.getSystemService(NotificationManager::class.java)
        Backup.checkStale(context)
        assertEquals(0, manager.activeNotifications.count { it.id == 7001 })
        now += STALE_AFTER_MS + 1
        Backup.checkStale(context)
        eventually { assertEquals(1, manager.activeNotifications.count { it.id == 7001 }) }
        assertNull(run())
        Backup.checkStale(context)
        eventually { assertEquals(0, manager.activeNotifications.count { it.id == 7001 }) }
    }

    @Test
    fun theJobsAreScheduledOnceWhenSetUp() {
        val scheduler = context.getSystemService(android.app.job.JobScheduler::class.java)
        // The real system, but not charging: the backup job stays pending instead of running into the next test.
        Backup.place = { system, job -> system.schedule(job) }
        shell("dumpsys battery unplug")
        try {
            eventually { assertEquals("false", shell("cmd jobscheduler get-battery-charging").trim()) }
            checkJobs(scheduler)
        } finally {
            Backup.unschedule(context)
            shell("dumpsys battery reset")
        }
    }

    private fun checkJobs(scheduler: android.app.job.JobScheduler) {
        Backup.schedule(context)
        assertTrue(scheduler.allPendingJobs.none { it.service.className.endsWith("BackupJobService") })
        configure()
        Backup.schedule(context)
        Backup.schedule(context)
        val ours = scheduler.allPendingJobs.filter { it.service.className.endsWith("BackupJobService") }
        assertEquals(2, ours.size)
        assertTrue(ours.any { it.isRequireCharging && it.isPeriodic })
        Backup.unschedule(context)
        assertTrue(scheduler.allPendingJobs.none { it.service.className.endsWith("BackupJobService") })
    }
}

/** A fake that tells what extra data a run was given. */
class FakeEngineApiSpy(private val seen: (String) -> Unit) : EngineApi by FakeEngineApi() {
    override fun backupRun(folder: dev.polymatheiia.pigeon.mobile.BackupFolder, key: ByteArray, extra: String, scope: String): String {
        seen(extra)
        return "{}"
    }
}
