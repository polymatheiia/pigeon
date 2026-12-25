package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The networks there are, whatever the number of accounts on each. */
enum class NetworkKind(val id: String, val label: String, val max: Int = Accounts.MAX) {
    MESSENGER("messenger", "Messenger"),
    WHATSAPP("whatsapp", "WhatsApp"),
    INSTAGRAM("instagram", "Instagram"),
    TELEGRAM("telegram", "Telegram"),
    MATRIX("matrix", "Matrix"),
    SIMPLEX("simplex", "SimpleX"),
    SIGNAL("signal", "Signal", max = 1),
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
    private fun builtIn(slot: String) = slot == HOME || slot == NetworkKind.TELEGRAM.id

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
