package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The networks there are, whatever the number of accounts on each, and what is so of each of them. */
enum class NetworkKind(
    val id: String,
    val label: String,
    /** Stands for the network in a row, so that a colour is never the only sign of which one a chat is on. */
    val mark: String,
    val colour: (Palette) -> Int,
    val max: Int = Accounts.MAX,
    /** Its accounts have a scope of their own in a backup. */
    val backedUp: Boolean = true,
    /** There is a login to end; a SimpleX profile has none. */
    val logsOut: Boolean = true,
    /** These link this phone to the one that has the account; the others are logged in to. */
    val links: Boolean = false,
    /** One more account is warned of: the network may ban for it. */
    val warnsOfMore: Boolean = true,
    /** What is shared there is text with a link to the post, which its thread opens. */
    val sharesPosts: Boolean = false,
    /** Unsending takes a message away for everyone without a word; elsewhere the others see that it was unsent. */
    val unsendsSilently: Boolean = false,
    /** Its chats are kept on this phone and can be deleted here. */
    val deletes: Boolean = false,
    /** Its chats are told that the owner is typing, where their switch says so. */
    val tellsTyping: Boolean = false,
    /** A member's identity can change and is then asked about, and whether a chat is encrypted may not be known yet. */
    val hasIdentities: Boolean = false,
    /** A group there has a menu of its own. */
    val hasGroupMenu: Boolean = false,
) {
    MESSENGER("messenger", "Messenger", "M", { it.networkMessenger }),
    WHATSAPP("whatsapp", "WhatsApp", "W", { it.networkWhatsapp }, links = true),
    INSTAGRAM("instagram", "Instagram", "I", { it.networkInstagram }, sharesPosts = true, unsendsSilently = true),
    TELEGRAM("telegram", "Telegram", "T", { it.networkTelegram }, backedUp = false, unsendsSilently = true),
    MATRIX("matrix", "Matrix", "X", { it.networkMatrix }, backedUp = false, tellsTyping = true, hasIdentities = true),
    SIMPLEX("simplex", "SimpleX", "P", { it.networkSimplex }, backedUp = false, logsOut = false, warnsOfMore = false, hasGroupMenu = true),
    SIGNAL("signal", "Signal", "S", { it.networkSignal }, max = 1, links = true),
    SMS("sms", "SMS", "#", { it.networkSms }, deletes = true, max = 1, backedUp = false, logsOut = false, warnsOfMore = false),
    ;

    /** False for Signal where the engine was built without it: nothing of it is shown. */
    val available get() = this != SIGNAL || SignalBuild.present()
}

/**
 * The accounts there is room for. A slot is an account's network name everywhere: in events, chat keys, files, person
 * links and backup scopes. The names from before there were several accounts stay, so nothing had to be moved.
 */
object Accounts {
    const val MAX = 5

    /** The session's own engine: a Messenger account that also keeps who is who for every other one. */
    const val HOME = "messenger"

    private const val MARKER = "added"

    private val all: Map<NetworkKind, List<String>> = NetworkKind.entries.associateWith { kind ->
        (1..kind.max).map { n -> if (n == 1 && kind != NetworkKind.WHATSAPP) kind.id else kind.id + n }
    }

    private val kinds: Map<String, NetworkKind> = all.flatMap { (kind, slots) -> slots.map { it to kind } }.toMap()

    fun slots(kind: NetworkKind): List<String> = all.getValue(kind)

    /** The kind of a slot, or null for a name that is no slot. */
    fun kindOf(network: String): NetworkKind? = kinds[network]

    /** 1 to [MAX]. */
    fun number(slot: String): Int = slots(requireNotNull(kindOf(slot)) { "unknown account" }).indexOf(slot) + 1

    /** Those every build has room for from the start, with no marker. */
    fun builtIn(slot: String) = slot == HOME || slot == NetworkKind.TELEGRAM.id

    fun dir(context: Context, slot: String) = File(context.filesDir, slot)

    fun isAdded(context: Context, slot: String) = builtIn(slot) || File(dir(context, slot), MARKER).exists()

    fun added(context: Context, kind: NetworkKind): List<String> = slots(kind).filter { isAdded(context, it) }

    /** The slot the next account of the kind takes, or null when all are taken. */
    fun free(context: Context, kind: NetworkKind): String? = slots(kind).firstOrNull { !isAdded(context, it) }

    /** Marks the slot as added. It does nothing for one already added. */
    fun mark(context: Context, slot: String) {
        requireNotNull(kindOf(slot)) { "unknown account" }
        if (!builtIn(slot)) File(dir(context, slot).apply { mkdirs() }, MARKER).createNewFile()
        refresh(context)
    }

    /** The kinds with more than one account. Kept, because a label is read for every row and banner. */
    @Volatile private var several: Set<NetworkKind> = emptySet()

    /** The names of the accounts that have told theirs, by slot. */
    private val names = ConcurrentHashMap<String, String>()

    /** Counts the accounts again: after a start, and after one was added or removed. */
    fun refresh(context: Context) {
        several = NetworkKind.entries.filter { added(context, it).size > 1 }.toSet()
    }

    /**
     * What an account is called on screen: the kind alone while it is the only one of its kind, else with its number and,
     * once known, its name. [accountName] is asked until it answers, and then the answer is kept.
     */
    fun label(slot: String, accountName: () -> String = { "" }): String {
        val kind = requireNotNull(kindOf(slot)) { "unknown account" }
        if (kind !in several) return kind.label
        val known = names[slot] ?: runCatching(accountName).getOrDefault("").also { if (it.isNotEmpty()) names[slot] = it }
        val numbered = "${kind.label} ${number(slot)}"
        return if (known.isEmpty()) numbered else "$numbered $known"
    }

    /** [label] without the account's name, which may be its phone number. */
    fun quietLabel(slot: String): String {
        val kind = requireNotNull(kindOf(slot)) { "unknown account" }
        return if (kind !in several) kind.label else "${kind.label} ${number(slot)}"
    }

    /** The account of the slot is gone: the next one there has a name of its own. */
    fun forget(slot: String) {
        names.remove(slot)
    }

    /** For tests: nothing is counted and no name is known. */
    fun reset() {
        several = emptySet()
        names.clear()
    }

    /** What an account is called before its name is known: "Messenger", "Messenger 2", "WhatsApp 1". */
    fun name(slot: String): String {
        val kind = requireNotNull(kindOf(slot)) { "unknown account" }
        return if (slot == kind.id) kind.label else "${kind.label} ${number(slot)}"
    }
}
