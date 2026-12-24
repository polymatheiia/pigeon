package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File

/** The networks there are, whatever the number of accounts on each. */
enum class NetworkKind(val id: String, val label: String) {
    MESSENGER("messenger", "Messenger"),
    WHATSAPP("whatsapp", "WhatsApp"),
    INSTAGRAM("instagram", "Instagram"),
    TELEGRAM("telegram", "Telegram"),
    SIMPLEX("simplex", "SimpleX"),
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
        (1..MAX).map { n -> if (n == 1 && kind != NetworkKind.WHATSAPP) kind.id else kind.id + n }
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
    }

    /** What an account is called before its name is known: "Messenger", "Messenger 2", "WhatsApp 1". */
    fun name(slot: String): String {
        val kind = requireNotNull(kindOf(slot)) { "unknown account" }
        return if (slot == kind.id) kind.label else "${kind.label} ${number(slot)}"
    }
}
