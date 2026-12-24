package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File

/**
 * The networks beside Messenger that this build has, each made from the function it reports changes to. Empty
 * unless the build has the owner's Telegram api_id and TDLib: without them there is no Telegram source, and the
 * login button is not shown.
 */
fun builtInSources(context: Context): List<((String) -> Unit) -> Source> {
    if (!Telegram.configured || !TdJson.available()) return emptyList()
    val app = context.applicationContext
    return listOf { emit -> telegramSource(app, emit) }
}

private fun telegramSource(app: Context, emit: (String) -> Unit): TelegramSource {
    val dir = File(app.filesDir, "telegram")
    dir.mkdirs()
    val key = DatabaseKey.load(File(app.filesDir, "telegram.key"), File(dir, "db/td.binlog"))
    val session = { TelegramSession(dir, key, { TdJson.open() }, BuildConfig.TELEGRAM_API_ID, BuildConfig.TELEGRAM_API_HASH, emit) }
    val source = TelegramSource(session(), app, newSession = session) { chatID, isGroup ->
        Engine.call(app, { api -> api.linkChat("telegram", chatID, isGroup) }) {}
    }
    source.emit = emit
    return source
}

/** What a network is called on screen, for the words that do not have the source at hand. */
fun networkLabel(network: String): String = when (network) {
    "messenger" -> "Messenger"
    "telegram" -> "Telegram"
    "instagram" -> "Instagram"
    in Accounts.slots(NetworkKind.SIMPLEX) -> Accounts.name(network)
    else -> network.replaceFirstChar { it.uppercase() }
}
