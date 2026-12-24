package dev.polymatheiia.pigeon

import android.content.Context
import android.os.PowerManager
import java.util.Date

/** The one thing a network asks of the owner now. */
enum class NetworkStep { RECONNECT, START_AGAIN, LOG_IN, LOG_IN_AGAIN, CONTINUE }

/** A network as Settings lists it, and as the chat list judges whether it wants the owner. */
data class NetworkItem(
    val network: String,
    val label: String,
    val state: SourceState,
    val loggedIn: Boolean,
    /** A login step waits to be finished. */
    val unfinished: Boolean = false,
    /** Messenger's encrypted history was not set up. */
    val noHistory: Boolean = false,
) {
    /** Null while it runs and is logged in. */
    val step: NetworkStep? get() = when (WayOut.of(state, network)) {
        WayOut.RECONNECT -> NetworkStep.RECONNECT
        WayOut.START_AGAIN -> NetworkStep.START_AGAIN
        WayOut.LOG_IN -> NetworkStep.LOG_IN_AGAIN
        WayOut.NONE -> if (unfinished) NetworkStep.CONTINUE else if (!loggedIn) NetworkStep.LOG_IN else null
    }

    /** There is a login, or what a stopped one left. */
    val canLogOut get() = !Simplex.isSlot(network) && loggedIn || (state.stopped != "" && network != "telegram" && !Simplex.isSlot(network))

    private val isWhatsApp get() = network in WhatsAppAccounts.slots

    /** Messenger and Telegram are offered by every build; WhatsApp and Instagram are here because the owner added them. */
    private val addedByOwner get() = isWhatsApp || Simplex.isSlot(network) || network == InstagramAccount.NETWORK

    val needsOwner get() = state.stopped != "" || step == NetworkStep.CONTINUE || (step == NetworkStep.LOG_IN && addedByOwner)

    fun stepText(context: Context): String = when (step) {
        null -> ""
        NetworkStep.RECONNECT -> context.getString(R.string.reconnect_network, label)
        NetworkStep.START_AGAIN -> context.getString(R.string.start_again)
        NetworkStep.LOG_IN -> context.getString(if (isWhatsApp) R.string.link_whatsapp else R.string.log_in_to, label)
        NetworkStep.LOG_IN_AGAIN -> context.getString(if (isWhatsApp) R.string.link_whatsapp_again else R.string.log_in_to_again, label)
        NetworkStep.CONTINUE -> context.getString(R.string.continue_login_to, label)
    }

    /** How it is, in words; a stop says why. */
    fun stateText(context: Context): CharSequence = when {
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
        one != null -> context.getString(if (one.state.stopped != "") R.string.networks_one_stopped else R.string.networks_one_logged_out, one.label)
        wanting.isNotEmpty() -> context.getString(R.string.networks_need_attention, wanting.size)
        else -> items.firstOrNull { it.state.waitingUntilMS > 0 }?.stateText(context)?.toString()
    }
}

/** The networks of [inbox]. Runs in the background. [askHistory]: also ask Messenger whether its history is set up. */
internal fun networkItems(inbox: Inbox, askHistory: Boolean = false): List<NetworkItem> = inbox.sources.map { source ->
    val state = runCatching { source.state() }.getOrDefault(SourceState())
    val api = (source as? EngineSource)?.api
    val loggedIn = when (source) {
        is TelegramSource -> source.session.auth.auth == TgAuth.READY
        is SimplexSource -> source.session.state.phase != SxPhase.NEEDS_PROFILE
        else -> runCatching { api?.loggedIn() }.getOrNull() ?: true
    }
    NetworkItem(
        source.network, source.label, state, loggedIn,
        unfinished = LoginProgress.pendingStepFor(source.network) != null,
        // While a login step runs this is refused; the next load asks again.
        noHistory = askHistory && source.network == "messenger" && state.stopped == "" && loggedIn &&
            !runCatching { api!!.historySetUp() }.getOrDefault(true),
    )
}

/** What the Networks area of Settings shows. */
data class NetworksState(
    val items: List<NetworkItem>,
    /** The WhatsApp slot that is still free, if any. */
    val freeSlot: String?,
    val instagramAdded: Boolean,
    /** Android lets the app run in the background. */
    val backgroundAllowed: Boolean,
) {
    companion object {
        fun load(context: Context, inbox: Inbox): NetworksState {
            val added = WhatsAppAccounts.added(context)
            return NetworksState(
                networkItems(inbox, askHistory = true), WhatsAppAccounts.slots.firstOrNull { it !in added }, InstagramAccount.added(context),
                context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
            )
        }
    }
}
