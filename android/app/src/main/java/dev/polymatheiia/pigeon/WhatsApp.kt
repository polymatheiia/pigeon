package dev.polymatheiia.pigeon

import android.content.Context
import dev.polymatheiia.pigeon.mobile.Listener
import dev.polymatheiia.pigeon.mobile.Mobile
import java.io.File

/** The two slots. A slot is added once its marker file exists, and then its engine opens at start. */
object WhatsAppAccounts {
    val slots = listOf("whatsapp1", "whatsapp2")

    private const val MARKER = "added"

    fun dir(context: Context, slot: String) = File(context.filesDir, slot)

    fun added(context: Context): List<String> =
        slots.filter { File(dir(context, it), MARKER).exists() }

    /** Adds the slot. It does nothing for one already added, and for one that is no slot. */
    fun add(context: Context, slot: String) {
        require(slot in slots) { "unknown WhatsApp account" }
        val dir = dir(context, slot).apply { mkdirs() }
        File(dir, MARKER).createNewFile()
    }

    /** The label of a slot before anyone is linked: "WhatsApp 1". */
    fun name(slot: String) = "WhatsApp ${slots.indexOf(slot) + 1}"
}

/** WhatsApp's groups are end-to-end encrypted, like its other chats; voice messages are Opus in Ogg. */
val WHATSAPP = EngineConfig("", 100_000_000L, VoiceFormat.OGG_OPUS)

/**
 * One WhatsApp account, which has an engine of its own. Linking it stays on the engine, as Messenger's does. The label is
 * "WhatsApp 1", and the number once the account is linked.
 */
fun whatsAppSource(slot: String, api: EngineNetwork, labelOf: (() -> String)? = null): EngineSource {
    // The number is asked of the engine until it is known, and then kept: a label is read for every row and banner.
    var number = ""
    return EngineSource(
        api, slot,
        {
            labelOf?.invoke() ?: WhatsAppAccounts.name(slot).let { name ->
                if (number.isEmpty()) number = runCatching { api.accountName() }.getOrDefault("")
                if (number.isEmpty()) name else "$name $number"
            }
        },
        WHATSAPP,
    )
}

/** The WhatsApp accounts of an inbox. */
fun Inbox.whatsAppSources(): List<Source> = sources.filter { it.engine != null && it.network in WhatsAppAccounts.slots }

/** One engine per account, each with its own directory and database key. */
fun openWhatsAppEngine(context: Context, slot: String, listener: (String) -> Unit): EngineApi {
    val dir = WhatsAppAccounts.dir(context, slot).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "$slot.key"), File(dir, "um.db"))
    val fileKey = Vault.key(context)
    try {
        return RealEngine(Mobile.openWhatsApp(dir.absolutePath, key, fileKey, slot, Listener { listener(it) }))
    } finally {
        key.fill(0)
        fileKey.fill(0)
    }
}

/** A source for each added account. Nothing opens for a slot that was not added. */
fun whatsAppSources(context: Context): List<((String) -> Unit) -> Source> =
    WhatsAppAccounts.added(context).map { slot -> Engine.whatsAppFactory(context, slot) }
