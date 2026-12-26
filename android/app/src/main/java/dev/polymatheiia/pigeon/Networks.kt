package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File

/**
 * The networks beside Messenger that this build has, each made from the function it reports changes to. Empty
 * unless the build has the owner's Telegram api_id and TDLib: without them there is no Telegram source, and the
 * login button is not shown.
 */
fun builtInSources(context: Context): List<((SourceEvent) -> Unit) -> Source> {
    if (!Telegram.configured || !TdJson.available()) return emptyList()
    val app = context.applicationContext
    // The first account only: those added since come from telegramExtraSources.
    return listOf { emit -> telegramSource(app, NetworkKind.TELEGRAM.id, emit) }
}

internal fun telegramSource(app: Context, slot: String, emit: (SourceEvent) -> Unit): TelegramSource {
    check(Telegram.configured) { "Telegram is not set up in this app" }
    val dir = Accounts.dir(app, slot)
    dir.mkdirs()
    val key = DatabaseKey.load(File(app.filesDir, "$slot.key"), File(dir, "db/td.binlog"))
    val session = { TelegramSession(dir, key, { TdJson.open() }, BuildConfig.TELEGRAM_API_ID, BuildConfig.TELEGRAM_API_HASH, emit) }
    val source = TelegramSource(session(), app, newSession = session, onLoggedOut = { Engine.removeLoggedOut(app, it) }) { chatID, isGroup ->
        Engine.call(app, { api -> api.linkChat(slot, chatID, isGroup) }) {}
    }
    source.emit = emit
    return source
}

/** What a notification that names nobody calls a network: an account's [label] may hold the owner's phone number. */
fun quietNetworkLabel(network: String, label: String = networkLabel(network)): String =
    if (Accounts.kindOf(network) != null) Accounts.quietLabel(network) else label

/** What a network is called on screen, for the words that do not have the source at hand. */
fun networkLabel(network: String): String = when {
    Accounts.kindOf(network) != null -> Accounts.label(network)
    else -> NetworkKind.entries.firstOrNull { it.id == network }?.label ?: network.replaceFirstChar { it.uppercase() }
}
