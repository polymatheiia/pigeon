package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.polymatheiia.pigeon.mobile.Listener
import dev.polymatheiia.pigeon.mobile.Mobile
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors

fun openRealEngine(dir: File, key: ByteArray, fileKey: ByteArray, listener: (String) -> Unit): EngineApi =
    RealEngine(Mobile.open(dir.absolutePath, key, fileKey, Listener { listener(it) }))

private fun openFromStorage(context: Context, listener: (String) -> Unit): EngineApi {
    val dir = Engine.dataDir(context).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "db.key"), File(dir, "um.db"))
    val fileKey = Vault.key(context)
    try {
        return openRealEngine(dir, key, fileKey, listener)
    } finally {
        key.fill(0)
        fileKey.fill(0)
    }
}

/** The one session of the process, and the threads its calls run on. */
object Engine {
    /** Tests put a fake here. */
    var open: (Context, (String) -> Unit) -> EngineApi = ::openFromStorage

    /** Networks beside Messenger, each made from the function it reports changes to. */
    var extraSources: List<((String) -> Unit) -> Source> = emptyList()

    /** The networks this build has of its own. Tests put none here, or a build with the api keys would reach Telegram. */
    var builtIn: (Context) -> List<((String) -> Unit) -> Source> = ::builtInSources

    /** Makes the source of a Messenger account beside the session's own. Tests put fakes here. */
    var messengerFactory: (Context, String) -> (((String) -> Unit) -> Source) = ::messengerAccount

    /** Makes the source of a WhatsApp account. Tests put fakes here. */
    var whatsAppFactory: (Context, String) -> (((String) -> Unit) -> Source) = ::whatsAppAccount

    /** Makes the source of an Instagram account. Tests put fakes here. */
    var instagramFactory: (Context, String) -> (((String) -> Unit) -> Source) = ::instagramAccount

    /** Makes the source of a Matrix account. Tests put fakes here. */
    var matrixFactory: (Context, String) -> (((String) -> Unit) -> Source) = ::matrixAccount
    /** Makes the source of the Signal account. Tests put fakes here. */
    var signalFactory: (Context, String) -> (((String) -> Unit) -> Source) = ::signalAccount

    /**
     * Names the engine's directory for temporary files, the app's cache: once, before any engine opens. Tests put
     * fakes here.
     */
    var setTempDir: (String) -> Unit = Mobile::setTempDir

    /** The chat whose thread is being looked at. */
    var onScreen: ChatKey? = null

    /** The chats of the person whose thread is being looked at: a message in any of them is seen. */
    @Volatile var onScreenPerson: Set<ChatKey> = emptySet()

    /** Told true when the first screen starts listening and false when the last one has stopped, as well as the sources. */
    var onForeground: (Boolean) -> Unit = {}

    @Volatile internal var others: List<Source> = emptyList()
    private val shown = Any()
    private var foreground = false
    var notifier: Notifier? = null
        private set
    private var session: Result<EngineApi>? = null
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    /** Each network's chats, kept until an event of that network says they changed. */
    val snapshot = Snapshot()

    internal val emit: (String) -> Unit = { payload ->
        // Once, here: a payload that is not an event is dropped, and no screen or listener sees it.
        val event = runCatching { parseEvent(payload) }.getOrNull()
        if (event != null) {
            // Before anything that reads: whoever looks after the event must see it. Progress changes no chat.
            if (event.type != "progress") runCatching { snapshot.changed(event.key.network) }
            main.post {
                // Screen or no screen; one that fails does not stop the rest.
                runCatching { notifier?.onEvent(event) }
                listeners.forEach { listener -> runCatching { listener(payload) } }
            }
        }
    }

    // One thread for reading, so that a newer state is never overtaken by an
    // older one. Calls that wait for the network must not hold it up.
    private val reads = Executors.newSingleThreadExecutor()
    internal val calls = Executors.newCachedThreadPool()

    internal fun onMain(work: () -> Unit) { main.post(work) }

    fun dataDir(context: Context) = File(context.filesDir, "engine")

    fun listen(listener: (String) -> Unit): Boolean {
        main.removeCallbacks(leave)
        val added = listeners.add(listener)
        setForeground(true)
        return added
    }

    fun unlisten(listener: (String) -> Unit): Boolean {
        val removed = listeners.remove(listener)
        // Moving from one screen to the next stops one listener a moment before the other starts.
        if (listeners.isEmpty()) main.postDelayed(leave, LEAVE_DELAY_MS)
        return removed
    }

    private val leave = Runnable { if (listeners.isEmpty()) setForeground(false) }

    private fun setForeground(on: Boolean) {
        val targets = synchronized(shown) {
            if (foreground == on) return
            foreground = on
            others
        }
        onForeground(on)
        for (source in targets) runCatching { source.foreground(on) }
    }

    private const val LEAVE_DELAY_MS = 1500L

    /** A failure to open stays: trying again could not go better. */
    @Synchronized
    internal fun api(context: Context): EngineApi {
        // Opening the database and the networks blocks, so never on the main thread. Checked before the try that
        // remembers a failure, or this one would be remembered as the engine's own.
        check(session != null || Looper.myLooper() != Looper.getMainLooper()) { "The engine is opened off the main thread." }
        return openSession(context)
    }

    private fun openSession(context: Context): EngineApi = (
        session ?: runCatching {
            notifier = Notifier(context)
            // Before an account can be opened or added.
            runCatching { LoggedOut.sweep(context.applicationContext) }
            runCatching { SimplexMove.sweep(context.applicationContext) }
            // Before a label is read.
            Accounts.refresh(context.applicationContext)
            // Without it the engine makes one of its own, so a failure does not stop the app.
            runCatching { setTempDir(context.applicationContext.cacheDir.absolutePath) }
            open(context.applicationContext, emit).also {
                val made = (extraSources + builtIn(context.applicationContext)).map { make -> make(emit) } +
                    // An account whose engine does not open leaves the others running.
                    (accountSources(context.applicationContext) + telegramExtraSources(context.applicationContext))
                        .mapNotNull { runCatching { it(emit) }.getOrNull() }
                others = made
                made.forEach { restoreOwed(context.applicationContext, it) }
                // A screen may have been shown before the networks were made.
                if (synchronized(shown) { foreground }) made.forEach { source -> runCatching { source.foreground(true) } }
            }
        }.also {
            session = it
            // It may open already stopped, and then no event says so.
            if (it.isSuccess) main.post { notifier?.checkStops() }
        }
        ).getOrThrow()

    /** A source made while a screen is shown starts in the foreground, as the ones made at start do. */
    internal fun inForeground(source: Source) {
        if (synchronized(shown) { foreground }) runCatching { source.foreground(true) }
    }

    /** The engine of a network that has one; the error names the network that has none. */
    internal fun engineOf(inbox: Inbox, network: String): EngineNetwork =
        inbox.source(network).engine ?: throw IllegalStateException("The network \"$network\" has no engine of its own.")

    @Synchronized
    fun inbox(api: EngineApi) = Inbox(listOf(EngineSource.messenger(api)) + others, api, snapshot)

    private fun <T> run(on: Executor, context: Context, work: (EngineApi) -> T, done: (Result<T>) -> Unit) {
        val application = context.applicationContext
        on.execute {
            val result = runCatching { work(api(application)) }
            main.post { done(result) }
        }
    }

    /**
     * Runs work on the engine of a network and hands the result to the main thread: Messenger's is the session's own,
     * the others have one each. A network that was not added fails.
     */
    fun <T> callFor(context: Context, network: String, work: (EngineNetwork) -> T, done: (Result<T>) -> Unit) =
        call(context, { api ->
            if (network == Accounts.HOME) work(api) else work(engineOf(inbox(api), network))
        }, done)

    /** Runs a read in the background and hands the result to the main thread. */
    fun <T> read(context: Context, work: (EngineApi) -> T, done: (Result<T>) -> Unit) =
        run(reads, context, work, done)

    /** The same for a call that may wait for the network. */
    fun <T> call(context: Context, work: (EngineApi) -> T, done: (Result<T>) -> Unit) =
        run(calls, context, work, done)

    /** Closes and forgets the session. For tests. */
    @Synchronized
    fun reset() {
        Fetches.reset()
        Pictures.reset()
        session?.getOrNull()?.close()
        session = null
        main.removeCallbacks(leave)
        others.forEach { runCatching { it.close() } }
        others = emptyList()
        synchronized(shown) { foreground = false }
        extraSources = emptyList()
        notifier?.close()
        notifier = null
        onScreen = null
        onScreenPerson = emptySet()
        snapshot.reset()
        LoginProgress.reset()
        messengerFactory = ::messengerAccount
        whatsAppFactory = ::whatsAppAccount
        instagramFactory = ::instagramAccount
        matrixFactory = ::matrixAccount
        signalFactory = ::signalAccount
        SignalLink.reset()
        TelegramAccounts.reset()
        MatrixAccounts.useForTests(null)
        Accounts.reset()
        listeners.clear()
    }
}
