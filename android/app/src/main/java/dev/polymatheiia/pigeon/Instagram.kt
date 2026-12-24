package dev.polymatheiia.pigeon

/**
 * Instagram: direct messages, one to one and in groups. Its chats are not end-to-end encrypted, groups included. The file
 * limit is what the connector's web session sends: a file over it is refused before it is copied.
 */
val INSTAGRAM = EngineConfig("not end-to-end encrypted", 25_000_000L, VoiceFormat.M4A)

/** One Instagram account's source. Logging in stays on the account's engine. */
fun instagramSource(api: EngineNetwork, slot: String = NetworkKind.INSTAGRAM.id) =
    EngineSource(api, slot, { Accounts.label(slot) { api.accountName() } }, INSTAGRAM)

private val LINK = Regex("""https?://[^\s<>"'\])]+""", RegexOption.IGNORE_CASE)

/**
 * The first link in a message that is to a page of instagram.com (www or not, http or https), or null. A shared post
 * or reel is text with such a link. Nothing else is taken for one: not another site whose name starts the same, nor a
 * link of another kind.
 */
fun instagramLink(body: String): String? = LINK.findAll(body).map { it.value.trimEnd('.', ',', ';', ':', '!', '?') }.firstOrNull { link ->
    val uri = android.net.Uri.parse(link)
    val host = uri.host?.lowercase()?.trimEnd('.')
    uri.userInfo == null && (host == "instagram.com" || host == "www.instagram.com")
}
