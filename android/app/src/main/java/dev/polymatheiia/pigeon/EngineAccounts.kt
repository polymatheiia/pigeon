package dev.polymatheiia.pigeon

import android.content.Context
import dev.polymatheiia.pigeon.mobile.Listener
import dev.polymatheiia.pigeon.mobile.Mobile
import dev.polymatheiia.pigeon.mobile.Session
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private val slotLocks = ConcurrentHashMap<String, Any>()

/**
 * Whoever opens or removes a slot's account holds its lock. Taken before the Engine's lock, never after.
 */
internal fun slotLock(slot: String): Any = slotLocks.getOrPut(slot) { Any() }

// The accounts beside the session's own: their engines, adding one while the app runs, and the wait for a WhatsApp code.

/** Adds the account of a slot, of any kind, and opens its source now, as a start would. The session's own is always there. */
fun Engine.addAccount(context: Context, slot: String) {
    val kind = requireNotNull(Accounts.kindOf(slot)) { "unknown account" }
    check(kind.available) { "This build of Pigeon has no ${kind.label}." }
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    if (slot == Accounts.HOME) return
    // A Telegram account added since the first is marked once it is open: a build without Telegram adds nothing. Any
    // other is marked first, and one whose engine does not open stays, unopened.
    val markFirst = slot !in TelegramAccounts.extra
    // A removal of the slot that is under way finishes first.
    synchronized(slotLock(slot)) {
        synchronized(this) {
            if (markFirst) Accounts.mark(application, slot)
            // The first Telegram account is one of the build's own, made with the session.
            if (!Accounts.builtIn(slot) && others.none { it.network == slot }) {
                if (!markFirst && !Accounts.isAdded(application, slot)) LoggedOut.discard(application, slot)
                val source = factoryOf(kind)(application, slot)(emit)
                if (!markFirst) Accounts.mark(application, slot)
                others = others + source.also { inForeground(it); restoreOwed(application, it) }
            }
        }
    }
    if (!markFirst) announce(slot)
}

/** Tells the screens that an account's state or chats changed. */
internal fun Engine.announce(network: String) =
    emit(SourceEvent("state", ChatKey(network, "")))

fun Engine.addWhatsApp(context: Context, slot: String) = addAccount(context, slot)

/** Adds the first Instagram account. */
fun Engine.addInstagram(context: Context) = addAccount(context, NetworkKind.INSTAGRAM.id)

/** How the source of an account is made, from the function it reports changes to. */
internal typealias Factory = (Context, String) -> (((SourceEvent) -> Unit) -> Source)

internal fun standardFactory(kind: NetworkKind): Factory = when (kind) {
    NetworkKind.MESSENGER -> ::messengerAccount
    NetworkKind.WHATSAPP -> ::whatsAppAccount
    NetworkKind.INSTAGRAM -> ::instagramAccount
    NetworkKind.TELEGRAM -> { context, slot -> { emit -> telegramSource(context, slot, emit) } }
    NetworkKind.MATRIX -> ::matrixAccount
    NetworkKind.SIMPLEX -> ::simplexAccount
    NetworkKind.SIGNAL -> ::signalAccount
    NetworkKind.SMS -> ::smsAccount
}

internal fun Engine.factoryOf(kind: NetworkKind): Factory = factories[kind] ?: standardFactory(kind)

/** A source for each account that was added, Telegram's apart. Nothing opens for a slot that was not. */
internal fun Engine.accountSources(context: Context): List<((SourceEvent) -> Unit) -> Source> =
    NetworkKind.entries.filter { it != NetworkKind.TELEGRAM && it != NetworkKind.SIMPLEX && it.available }.flatMap { kind ->
        Accounts.added(context, kind).filter { it != Accounts.HOME }.map { recorded(context, it, factoryOf(kind)(context, it)) }
    } +
        // None where there is no core.
        simplexSources(context).mapIndexed { i, make -> recorded(context, Accounts.added(context, NetworkKind.SIMPLEX)[i], make) } +
        smsSources(context)

/**
 * [make], which writes to the log which account did not open and as what kind of error. The error's own text is left
 * out: it may name a person or quote a message. The account still counts as added, so Accounts shows it as not opened.
 */
internal fun recorded(
    context: Context,
    slot: String,
    make: ((SourceEvent) -> Unit) -> Source,
): ((SourceEvent) -> Unit) -> Source = { emit ->
    runCatching { make(emit) }.onFailure { error ->
        runCatching {
            val line = JSONObject().put("level", "error").put("time", Instant.now().toString()).put("component", "app")
                .put("action", "open account").put("code", "$slot: ${error.javaClass.name}")
            File(Engine.dataDir(context).apply { mkdirs() }, "masked.log").appendText("$line\n")
        }
    }.getOrThrow()
}

internal fun matrixAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    MatrixAccounts.source(context, slot, emit)
}

internal fun messengerAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    EngineSource.messenger(openAccountEngine(context, slot, emit, Mobile::openMessenger), slot)
}

internal fun whatsAppAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    whatsAppSource(slot, openAccountEngine(context, slot, emit, Mobile::openWhatsApp))
}

internal fun instagramAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    instagramSource(openAccountEngine(context, slot, emit, Mobile::openInstagram), slot)
}

internal fun signalAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit ->
    signalSource(openAccountEngine(context, slot, emit, SignalBuild::open), slot)
}

/** One engine per account, each with its own directory and database key. */
private fun openAccountEngine(
    context: Context,
    slot: String,
    emit: (SourceEvent) -> Unit,
    open: (String, ByteArray, ByteArray, String, Listener) -> Session,
): EngineApi {
    val dir = Accounts.dir(context, slot).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "$slot.key"), File(dir, "um.db"))
    val fileKey = Vault.key(context)
    val heard = engineListener(emit)
    try {
        return RealEngine(open(dir.absolutePath, key, fileKey, slot, Listener { heard(it) }))
    } finally {
        key.fill(0)
        fileKey.fill(0)
    }
}

/**
 * A source's backup scope belongs to its account: when its engine is made, what a restore owed it is restored, off
 * the caller's thread, and the screens are told the account's chats changed.
 */
internal fun Engine.restoreOwed(application: Context, source: Source) {
    val engine = source.engine ?: return
    if (source.network !in BackupSettings(application).owed) return
    calls.execute {
        if (runCatching { Backup.restoreOwed(application, source.network, engine) }.getOrDefault(false)) {
            announce(source.network)
        }
    }
}

/**
 * Waits for the code that an account shows to be entered on the phone. The wait belongs to no screen: leaving
 * one does not end it, and ending it would end the link. Screens are told when it is over, whatever its result.
 * Only one wait runs for an account; a second call does nothing.
 */
fun Engine.waitWhatsApp(context: Context, slot: String, done: (Result<Step>) -> Unit) {
    if (!LoginProgress.startWaiting(slot)) return
    call(context, { api -> parseStep(engineOf(inbox(api), slot).waitLogin()) }) { result ->
        // The code is spent, entered or not.
        LoginProgress.endWaiting(slot)
        done(result)
        announce(slot)
    }
}
