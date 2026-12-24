package dev.polymatheiia.pigeon

/** WhatsApp's groups are end-to-end encrypted, like its other chats; voice messages are Opus in Ogg. */
val WHATSAPP = EngineConfig("", 100_000_000L, VoiceFormat.OGG_OPUS)

/**
 * One WhatsApp account, which has an engine of its own. Linking it stays on the engine, as Messenger's does. Its name in
 * the label is the number it is linked as.
 */
fun whatsAppSource(slot: String, api: EngineNetwork, labelOf: (() -> String)? = null) =
    EngineSource(api, slot, labelOf ?: { Accounts.label(slot) { api.accountName() } }, WHATSAPP)

/** The WhatsApp accounts of an inbox. */
fun Inbox.whatsAppSources(): List<Source> =
    sources.filter { it.engine != null && Accounts.kindOf(it.network) == NetworkKind.WHATSAPP }
