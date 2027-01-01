package dev.polymatheiia.pigeon

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val RUN_JOB = 71
private const val CHECK_JOB = 72
private const val CHANNEL = "backup"
private const val STALE_NOTICE = 7001
private const val CANCEL_GRACE_MS = 10_000L
private const val DAY_MS = 24 * 60 * 60 * 1000L

/** The backup as the rest of the app sees it: one run over every engine, and the notice when runs stop finishing. */
object Backup {
    /** Tests put a folder of their own here. */
    val defaultFolderFactory: (Context, Uri) -> BackupFolder = { context, uri ->
        SafFolder(TreeDocuments(context.contentResolver, uri))
    }
    var folderFactory: (Context, Uri) -> BackupFolder = defaultFolderFactory

    var clock: () -> Long = System::currentTimeMillis

    /** Hands a job to the system, which may start it at once. Tests keep it from doing so. */
    var place: (JobScheduler, JobInfo) -> Unit = { scheduler, job -> scheduler.schedule(job) }

    /** How long a run waits for the engines before it tells them to stop. Tests shorten it. */
    @Volatile var waitMS: Long = 30 * 60 * 1000L

    /** What the app itself adds to a backup: the look settings (not the background picture, which is a file). */
    val defaultExtras: (Context) -> Map<String, String> = { AppSettings(it).export() }

    /** What a restore does with them: takes in the look settings that are not yet chosen on this install. */
    val defaultRestoreExtras: (Context, Map<String, String>) -> Unit = { context, extras -> AppSettings(context).import(extras) }

    /** The app's own data that goes in the backup, by key. The settings that other parts add go here. */
    var extras: (Context) -> Map<String, String> = defaultExtras

    /** Gives the app's own data back when a backup is restored. */
    var restoreExtras: (Context, Map<String, String>) -> Unit = defaultRestoreExtras

    /** Every engine with its own store (Messenger's is the api itself, and is listed once), with the name its pieces carry in the folder. */
    fun engines(api: EngineApi): List<Pair<String, EngineBackup>> =
        listOf<Pair<String, EngineBackup>>(Accounts.HOME to api) +
            Engine.inbox(api).sources.filter { it.engine != null && it.network != Accounts.HOME }.map { it.network to it.engine!! }

    /** The scopes of the accounts that can be added later; the session's own is always there, and Telegram and SimpleX keep none. */
    val accountScopes: List<String> =
        NetworkKind.entries.filter { it.backedUp }.flatMap(Accounts::slots) - Accounts.HOME

    /**
     * After a restore: the scopes it did not reach for want of an engine are owed. The owner is asked about each once
     * its account is there ([restoreOwed]), and until then no run writes to it.
     */
    fun oweScopesWithoutEngine(context: Context, restored: Collection<String>) {
        BackupSettings(context).owe(accountScopes.filter { it !in restored }.toSet())
    }

    /**
     * Restores an account's owed scope with the key this phone holds, on the owner's word only: a scope is named by the
     * account's slot, so it may hold another account's chats. It carries the confirmation, as a logged-in account
     * already holds chats; a restore only adds. Blocks. Returns null when nothing is owed or there is no backup, and
     * throws when the restore did not work: the scope then stays owed.
     */
    fun restoreOwed(context: Context, network: String, engine: EngineBackup): JSONObject? {
        val app = context.applicationContext
        val settings = BackupSettings(app)
        if (network !in settings.owed) return null
        val uri = settings.folder ?: return null
        check(lock.tryLock()) { ALREADY_RUNNING }
        try {
            val key = keyStore(app).load() ?: return null
            try {
                val result = JSONObject(engine.backupRestoreWithKey(folderFactory(app, Uri.parse(uri)), key, network, true))
                settings.paid(network)
                return result
            } finally {
                key.fill(0)
            }
        } finally {
            lock.unlock()
        }
    }

    private val lock = java.util.concurrent.locks.ReentrantLock()

    fun keyStore(context: Context) = BackupKey(File(context.applicationContext.filesDir, "backup.key"))

    /**
     * Backs up every engine's store into the chosen folder, once. Blocks, so it never runs on the main thread.
     * Returns null when all finished, else a short note that holds no message text.
     */
    fun runNow(context: Context): String? {
        // A second run is refused, not queued behind the first for up to half an hour.
        if (!lock.tryLock()) return ALREADY_RUNNING
        // Here and nowhere later: a stop may come at any point from now on.
        stopRequested = false
        active = true
        try {
            return runLocked(context)
        } finally {
            active = false
            lock.unlock()
        }
    }

    const val ALREADY_RUNNING = "already running"
    const val STOPPED = "stopped"

    /** The engines of the run that is going, or empty. */
    @Volatile private var running: List<EngineBackup> = emptyList()
    @Volatile private var stopRequested = false
    @Volatile private var blobs = false

    /** A run is going, so a [stop] is meant for it, whatever part of it is at work. */
    @Volatile private var active = false

    /**
     * Stops the run that is going: each engine ends its call between two pieces, and the engines not yet started are
     * not started. Does not block, so the system's stop callback can call it. Does nothing when no run is going.
     */
    fun stop() {
        if (!active) return
        stopRequested = true
        val engines = running
        engines.forEach { runCatching { it.backupCancel() } }
        if (blobs) runCatching { Mobile.cancelBlobs() }
    }

    private fun runLocked(context: Context): String? = run {
        check(Looper.myLooper() != Looper.getMainLooper()) { "a backup run blocks" }
        val app = context.applicationContext
        val settings = BackupSettings(app)
        val uri = settings.folder ?: return@run "not set up"
        val key = keyStore(app).load() ?: return@run "key missing".also { settings.failed(it) }
        // Both can throw (a revoked folder permission, a bad extra): that is a failed run, not a dead process.
        val (folder, extra) = try {
            folderFactory(app, Uri.parse(uri)) to JSONObject(extras(app)).toString()
        } catch (t: Throwable) {
            return@run describe(t).also { settings.failed(it) }
        }
        val done = CountDownLatch(1)
        val note = java.util.concurrent.atomic.AtomicReference<String?>("did not finish")
        var profiles = emptyList<SimplexSource>()
        Engine.call(app, { api ->
            // A run would merge this account into an owed scope before the owner has said the two belong together.
            val owed = settings.owed
            val engines = engines(api).filter { it.first !in owed }
            profiles = Engine.inbox(api).sources.filterIsInstance<SimplexSource>()
            running = engines.map { it.second }
            try {
                // One engine failing leaves the others backed up; a stop leaves the rest alone.
                val failure = engines.mapNotNull { (scope, engine) ->
                    if (stopRequested) return@mapNotNull IllegalStateException(STOPPED)
                    runCatching {
                        engine.setBackupDisappearing(settings.keepDisappearing)
                        engine.backupRun(folder, key, if (scope == Accounts.HOME) extra else "", scope)
                    }.exceptionOrNull()
                }.firstOrNull()
                if (stopRequested) STOPPED else failure?.let { describe(it) }
            } finally {
                running = emptyList()
            }
        }) { result ->
            note.set(result.getOrElse { describe(it) })
            done.countDown()
        }
        if (!done.await(waitMS, TimeUnit.MILLISECONDS)) {
            // The engine's call cannot be left going when nobody waits for it: it is told to end between two
            // pieces, and given a moment to say so.
            stop()
            done.await(CANCEL_GRACE_MS, TimeUnit.MILLISECONDS)
        }
        var finished = note.get()
        // SimpleX profiles keep their own databases, and have no engine: after the engines, on this thread. An engine
        // that failed does not keep them from being backed up; a stop or a run still going does.
        var refusal: String? = null
        if (done.count == 0L) {
            if (finished != STOPPED) {
                blobs = true
                try {
                    val own = SimplexBackup.all(app, profiles, folder, key, settings.keepDisappearing) { stopRequested }
                    finished = finished ?: own.failure
                    refusal = own.refusal
                    if (own.failure != STOPPED) settings.timedHeld = own.held.orEmpty()
                } finally {
                    blobs = false
                }
            }
            // Only once no engine holds it.
            key.fill(0)
        }
        // A profile that is turned down does not make the backup of the rest a failed one, which would raise the notice
        // that nothing was saved. Its words stay on the Backup screen, and a run asked for by hand says them.
        if (finished == null) settings.succeeded(clock()) else settings.failed(finished)
        if (finished == null) refusal?.also(settings::failed) else finished
    }

    /** What went wrong, without what the error said: its text may name files. */
    private fun describe(e: Throwable): String =
        if (e.message?.startsWith(BackupWrongPassphrase) == true) "wrong passphrase" else e.javaClass.simpleName

    /** Tells the owner when three days have passed without a finished backup, and takes the notice back after one. */
    fun checkStale(context: Context) {
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!BackupSettings(app).stale(clock())) {
            manager.cancel(STALE_NOTICE)
            return
        }
        manager.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.backup_open), NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            app,
            0,
            Intent(app, BackupActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            STALE_NOTICE,
            android.app.Notification.Builder(app, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(app.getString(R.string.backup_no_backup_for_3_days))
                .setContentText(app.getString(R.string.backup_open_the_backup_settings_to))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** Sets up the daily run, while charging, and the check that tells when it has not finished. Once is enough. */
    fun schedule(context: Context) {
        val app = context.applicationContext
        if (!BackupSettings(app).configured) return
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(RUN_JOB) == null) {
            place(
                scheduler,
                JobInfo.Builder(RUN_JOB, ComponentName(app, BackupJobService::class.java))
                    .setRequiresCharging(true)
                    .setPeriodic(DAY_MS)
                    .setPersisted(true)
                    .build(),
            )
        }
        if (scheduler.getPendingJob(CHECK_JOB) == null) {
            place(
                scheduler,
                JobInfo.Builder(CHECK_JOB, ComponentName(app, BackupJobService::class.java))
                    .setPeriodic(DAY_MS / 2)
                    .setPersisted(true)
                    .build(),
            )
        }
    }

    fun unschedule(context: Context) {
        val scheduler = context.applicationContext.getSystemService(JobScheduler::class.java)
        scheduler.cancel(RUN_JOB)
        scheduler.cancel(CHECK_JOB)
        context.applicationContext.getSystemService(NotificationManager::class.java).cancel(STALE_NOTICE)
    }
}

class BackupJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            try {
                if (params.jobId == RUN_JOB) Backup.runNow(this)
                Backup.checkStale(this)
            } catch (t: Throwable) {
                // Only the kind: what failed may name a file.
                android.util.Log.w("Backup", "A backup job failed: ${t.javaClass.name}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    // Stopped by the system, for example when the charger came out: the Go run is told to end, and the next period tries again.
    override fun onStopJob(params: JobParameters): Boolean {
        Backup.stop()
        return false
    }
}
