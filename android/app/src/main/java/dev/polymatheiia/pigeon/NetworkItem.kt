package dev.polymatheiia.pigeon

import android.content.Context
import android.os.PowerManager
import java.util.Date

/** The one thing a network asks of the owner now. */
enum class NetworkStep { RECONNECT, START_AGAIN, LOG_IN, LOG_IN_AGAIN, CONTINUE }

/** An account as the Accounts screen lists it, and as the chat list judges whether it wants the owner. */
data class NetworkItem(
    val network: String,
    val label: String,
    val state: SourceState,
    val loggedIn: Boolean,
    /** A login step waits to be finished. */
    val unfinished: Boolean = false,
    /** Messenger's encrypted history was not set up. */
    val noHistory: Boolean = false,
    /** False for an added account whose engine did not open at the start: nothing of it runs. */
    val opened: Boolean = true,
    /** How Signal's history from the phone is going, "" with nothing to say. See [EngineLogin.historyState]. */
    val history: String = "",
) {
    /** Null while it runs and is logged in. */
    val step: NetworkStep? get() = if (!opened) null else when (WayOut.of(state, network)) {
        WayOut.RECONNECT -> NetworkStep.RECONNECT
        WayOut.START_AGAIN -> NetworkStep.START_AGAIN
        WayOut.LOG_IN -> NetworkStep.LOG_IN_AGAIN
        WayOut.NONE -> if (unfinished) NetworkStep.CONTINUE else if (!loggedIn) NetworkStep.LOG_IN else null
    }

    /** There is a login, or what a stopped one left. A SimpleX profile has none: it is removed where it is set up. */
    val canLogOut get() = kind != NetworkKind.SIMPLEX && (loggedIn || (state.stopped != "" && kind != NetworkKind.TELEGRAM))

    /** Null for a network that is no account. */
    val kind get() = Accounts.kindOf(network)

    /** These link this phone to the one that has the account; the others are logged in to. */
    private val links get() = kind == NetworkKind.WHATSAPP || kind == NetworkKind.SIGNAL

    /** The first Messenger and Telegram accounts are there in every build; any other is here because the owner added it. */
    private val addedByOwner get() = kind != null && network != Accounts.HOME && network != NetworkKind.TELEGRAM.id

    /** An account the owner added and never logged in to, or logged out of where that keeps it. */
    val removable get() = addedByOwner && !canLogOut && !profileKept

    /** A SimpleX profile exists nowhere else: one tap in a list does not remove it. */
    private val profileKept get() = kind == NetworkKind.SIMPLEX && opened && (loggedIn || state.stopped != "")

    val needsOwner get() = !opened || state.stopped != "" || step == NetworkStep.CONTINUE || (step == NetworkStep.LOG_IN && addedByOwner)

    fun stepText(context: Context): String = when (step) {
        null -> ""
        NetworkStep.RECONNECT -> context.getString(R.string.reconnect_network, label)
        NetworkStep.START_AGAIN -> context.getString(R.string.start_again)
        NetworkStep.LOG_IN -> context.getString(if (links) R.string.link_whatsapp else R.string.log_in_to, label)
        NetworkStep.LOG_IN_AGAIN -> context.getString(if (links) R.string.link_whatsapp_again else R.string.log_in_to_again, label)
        NetworkStep.CONTINUE -> context.getString(R.string.continue_login_to, label)
    }

    /** What is said of the history, or null. */
    fun historyText(context: Context): String? = when (history) {
        "pending" -> R.string.signal_history_pending
        "done" -> R.string.signal_history_done
        "failed" -> R.string.signal_history_failed
        "none" -> R.string.signal_history_none
        else -> null
    }?.let(context::getString)

    /** How it is, in words; a stop says why. */
    fun stateText(context: Context): CharSequence = when {
        !opened -> context.getString(R.string.network_not_opened, label)
        state.stopped != "" -> Halts.banner(state.stopped, label)
        state.waitingUntilMS > 0 -> context.getString(R.string.network_connects_at, label, clock(context, state.waitingUntilMS))
        loggedIn -> context.getString(R.string.network_logged_in, label)
        else -> context.getString(R.string.network_not_logged_in, label)
    }
}

/** A time of day as the owner's phone writes it: 12 or 24 hours, in their language. */
private fun clock(context: Context, ms: Long) = android.text.format.DateFormat.getTimeFormat(context).format(Date(ms))

/** The line over the chats: what wants the owner, or when a network connects again; null when there is nothing to say. */
internal fun networksLine(context: Context, items: List<NetworkItem>): String? {
    val wanting = items.filter { it.needsOwner }
    val one = wanting.singleOrNull()
    return when {
        one != null -> context.getString(if (one.state.stopped != "" || !one.opened) R.string.networks_one_stopped else R.string.networks_one_logged_out, one.label)
        wanting.isNotEmpty() -> context.getString(R.string.networks_need_attention, wanting.size)
        else -> items.firstOrNull { it.state.waitingUntilMS > 0 }?.stateText(context)?.toString()
    }
}

/** The networks of [inbox]. Runs in the background. [askHistory]: also ask Messenger whether its history is set up. */
internal fun networkItems(context: Context, inbox: Inbox, askHistory: Boolean = false): List<NetworkItem> =
    openItems(inbox, askHistory) + unopenedItems(context, inbox)

/** Added accounts that have no source: what they get does not arrive, so the owner has to know, and can remove them. */
private fun unopenedItems(context: Context, inbox: Inbox): List<NetworkItem> {
    val open = inbox.sources.map { it.network }.toSet() + Accounts.HOME + NetworkKind.TELEGRAM.id
    return NetworkKind.entries.filter { it.available }.flatMap { Accounts.added(context, it) }.filter { it !in open }
        .map { NetworkItem(it, Accounts.label(it), SourceState(), loggedIn = false, opened = false) }
}

private fun openItems(inbox: Inbox, askHistory: Boolean): List<NetworkItem> = inbox.sources.map { source ->
    val state = runCatching { source.state() }.getOrDefault(SourceState())
    val api = (source as? EngineSource)?.api
    val loggedIn = when (source) {
        is TelegramSource -> source.session.auth.auth == TgAuth.READY
        // A kept login counts before it was gone on with: offering to sign in then would replace it.
        is MatrixSource -> source.session.kept && source.session.stoppedReason().isEmpty()
        is SimplexSource -> source.session.state.phase != SxPhase.NEEDS_PROFILE
        else -> runCatching { api?.loggedIn() }.getOrNull() ?: true
    }
    NetworkItem(
        source.network, source.label, state, loggedIn,
        unfinished = LoginProgress.pendingStepFor(source.network) != null,
        history = if (Accounts.kindOf(source.network) == NetworkKind.SIGNAL && state.stopped == "" && loggedIn) {
            runCatching { api!!.historyState() }.getOrDefault("")
        } else {
            ""
        },
        // While a login step runs this is refused; the next load asks again.
        noHistory = askHistory && Accounts.kindOf(source.network) == NetworkKind.MESSENGER && state.stopped == "" && loggedIn &&
            !runCatching { api!!.historySetUp() }.getOrDefault(true),
    )
}

/** What Settings and the Accounts screen show of the accounts. */
data class NetworksState(
    val items: List<NetworkItem>,
    /** The slot the next account of a kind takes; a kind with no room, or that this build has not, is left out. */
    val free: Map<NetworkKind, String>,
    /** The kinds that have an account already: one more is warned about. */
    val taken: Set<NetworkKind>,
    /** Android lets the app run in the background. */
    val backgroundAllowed: Boolean,
) {
    companion object {
        fun load(context: Context, inbox: Inbox): NetworksState {
            val items = networkItems(context, inbox, askHistory = true)
            // Telegram's first account is there in every build that has Telegram at all.
            // SimpleX is offered only where its core is, Signal only where the engine has it.
            val kinds = NetworkKind.entries.filter { kind ->
                kind.available && (kind != NetworkKind.TELEGRAM || items.any { it.kind == kind }) && (kind != NetworkKind.SIMPLEX || Simplex.available)
            }
            return NetworksState(
                items,
                kinds.mapNotNull { kind -> Accounts.free(context, kind)?.let { kind to it } }.toMap(),
                kinds.filter { Accounts.added(context, it).isNotEmpty() }.toSet(),
                context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            )
        }
    }
}
