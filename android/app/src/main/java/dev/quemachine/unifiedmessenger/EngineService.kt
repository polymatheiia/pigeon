package dev.quemachine.unifiedmessenger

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
import dev.quemachine.unifiedmessenger.mobile.Listener
import dev.quemachine.unifiedmessenger.mobile.Mobile
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors

fun openRealEngine(dir: File, key: ByteArray, listener: (String) -> Unit): EngineApi =
    RealEngine(Mobile.open(dir.absolutePath, key, Listener { listener(it) }))

private fun openFromStorage(context: Context, listener: (String) -> Unit): EngineApi {
    val dir = Engine.dataDir(context).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "db.key"), File(dir, "um.db"))
    try {
        return openRealEngine(dir, key, listener)
    } finally {
        key.fill(0)
    }
}

/** The one session of the process, and the threads its calls run on. */
object Engine {
    /** Tests put a fake here. */
    var open: (Context, (String) -> Unit) -> EngineApi = ::openFromStorage

    /** The step each network's login is at ("messenger" for Messenger's), for when its screen was left. */
    private val pendingSteps = java.util.concurrent.ConcurrentHashMap<String, Step>()

    /** Messenger's. */
    var pendingStep: Step?
        get() = pendingSteps["messenger"]
        set(step) = pendingStepFor("messenger", step)

    fun pendingStepFor(network: String): Step? = pendingSteps[network]

    fun pendingStepFor(network: String, step: Step?) {
        if (step == null) pendingSteps.remove(network) else pendingSteps[network] = step
    }

    /** Networks beside Messenger, each made from the function it reports changes to. */
    var extraSources: List<((String) -> Unit) -> Source> = emptyList()

    /** Makes the source of a WhatsApp account. Tests put fakes here. */
    var whatsAppFactory: (Context, String) -> (((String) -> Unit) -> Source) = { context, slot ->
        { emit -> whatsAppSource(slot, openWhatsAppEngine(context, slot, emit)) }
    }

    /** Makes the source of the Instagram account. Tests put a fake here. */
    var instagramFactory: (Context) -> (((String) -> Unit) -> Source) = { context ->
        { emit -> instagramSource(openInstagramEngine(context, emit)) }
    }

    /** The display_and_wait step each WhatsApp account's login is at, so that a screen left can be opened again. */
    private val pendingWhatsApp = java.util.concurrent.ConcurrentHashMap<String, Step>()

    /** The accounts whose engine is waiting for the code to be entered. Only one such wait runs at a time. */
    private val waitingWhatsApp: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The chat whose thread is being looked at. */
    var onScreen: ChatKey? = null

    /** The chats of the person whose thread is being looked at: a message in any of them is seen. */
    @Volatile var onScreenPerson: Set<ChatKey> = emptySet()

    /** Told true when the first screen starts listening and false when the last one has stopped, as well as the sources. */
    var onForeground: (Boolean) -> Unit = {}

    @Volatile private var others: List<Source> = emptyList()
    private val shown = Any()
    private var foreground = false
    var notifier: Notifier? = null
        private set
    private var session: Result<EngineApi>? = null
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    /** Each network's chats, kept until an event of that network says they changed. */
    val snapshot = Snapshot()

    private val emit: (String) -> Unit = { payload ->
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
    private val calls = Executors.newCachedThreadPool()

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
            open(context.applicationContext, emit).also {
                val made = (extraSources + builtInSources(context.applicationContext)).map { make -> make(emit) } +
                    // An account whose engine does not open leaves the others running.
                    (whatsAppSources(context.applicationContext) + instagramSources(context.applicationContext))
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

    /** Adds the account and opens its engine now, as a start would. */
    @Synchronized
    fun addWhatsApp(context: Context, slot: String) {
        val application = context.applicationContext
        // The session first: a failure to open it stays.
        api(application)
        WhatsAppAccounts.add(application, slot)
        if (others.none { it.network == slot }) {
            others = others + whatsAppFactory(application, slot)(emit).also { inForeground(it); restoreOwed(application, it) }
        }
    }

    /** Adds the Instagram account and opens its engine now, as a start would. */
    @Synchronized
    fun addInstagram(context: Context) {
        val application = context.applicationContext
        // The session first: a failure to open it stays.
        api(application)
        InstagramAccount.add(application)
        if (others.none { it.network == InstagramAccount.NETWORK }) {
            others = others + instagramFactory(application)(emit).also { inForeground(it); restoreOwed(application, it) }
        }
    }

    /**
     * A source's backup scope belongs to its account: when its engine is made, what a restore owed it is restored, off
     * the caller's thread, and the screens are told the account's chats changed.
     */
    private fun restoreOwed(application: Context, source: Source) {
        val engine = source.engine ?: return
        if (source.network !in BackupSettings(application).owed) return
        calls.execute {
            if (runCatching { Backup.restoreOwed(application, source.network, engine) }.getOrDefault(false)) {
                emit(org.json.JSONObject().put("type", "state").put("network", source.network).put("chatID", "").toString())
            }
        }
    }

    /** A source made while a screen is shown starts in the foreground, as the ones made at start do. */
    private fun inForeground(source: Source) {
        if (synchronized(shown) { foreground }) runCatching { source.foreground(true) }
    }

    /**
     * Waits for the code that an account shows to be entered on the phone. The wait belongs to no screen: leaving
     * one does not end it, and ending it would end the link. Screens are told when it is over, whatever its result.
     * Only one wait runs for an account; a second call does nothing.
     */
    fun waitWhatsApp(context: Context, slot: String, done: (Result<Step>) -> Unit) {
        if (!waitingWhatsApp.add(slot)) return
        call(context, { api -> parseStep(engineOf(inbox(api), slot).waitLogin()) }) { result ->
            waitingWhatsApp.remove(slot)
            // The code is spent, entered or not.
            pendingWhatsApp.remove(slot)
            done(result)
            emit(org.json.JSONObject().put("type", "state").put("network", slot).put("chatID", "").toString())
        }
    }

    /** The code of a WhatsApp link that was asked for and not yet entered, kept for a screen that comes back. */
    fun pendingStep(slot: String): Step? = pendingWhatsApp[slot]
    fun keepPendingStep(slot: String, step: Step) { pendingWhatsApp[slot] = step }
    fun dropPendingStep(slot: String) { pendingWhatsApp.remove(slot) }
    fun waitingForCode(slot: String): Boolean = slot in waitingWhatsApp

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
            if (network == "messenger") work(api) else work(engineOf(inbox(api), network))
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
        pendingSteps.clear()
        pendingWhatsApp.clear()
        waitingWhatsApp.clear()
        whatsAppFactory = { context, slot -> { emit -> whatsAppSource(slot, openWhatsAppEngine(context, slot, emit)) } }
        instagramFactory = { context -> { emit -> instagramSource(openInstagramEngine(context, emit)) } }
        listeners.clear()
    }
}

/** Keeps the process, and so the connection, alive while the app is not shown. */
class EngineService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel("engine", "Connection", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = notification(this, channel.id)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
        Engine.call(this, {}) {}
        // Reminders and scheduled sends are due at a time: see them now, after a boot or a kill, and then now and then.
        DueWork.startTicker(this)
        // Started again after a kill. The engine's connect limit holds back a loop.
        return START_STICKY
    }

    companion object {
        /** The standing notification: a tap on it opens the app. */
        internal fun notification(context: Context, channelId: String): Notification = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Unified messenger is running")
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    context, 0, Intent(context, ChatListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }
}
