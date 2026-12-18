package dev.quemachine.unifiedmessenger

import android.content.Context
import dev.quemachine.unifiedmessenger.mobile.Listener
import dev.quemachine.unifiedmessenger.mobile.Mobile
import java.io.File

/** The one Instagram account. It is added once, and then its engine opens at start. */
object InstagramAccount {
    const val NETWORK = "instagram"
    private const val MARKER = "added"

    fun dir(context: Context) = File(context.filesDir, NETWORK)

    fun added(context: Context) = File(dir(context), MARKER).exists()

    /** Adds the account. It does nothing for one already added. */
    fun add(context: Context) {
        File(dir(context).apply { mkdirs() }, MARKER).createNewFile()
    }
}

/** A source that has an engine of its own, which logging in stays on. */
interface EngineBacked {
    val api: EngineApi
}

/**
 * Instagram: direct messages, one to one and in groups. Its chats are not end-to-end encrypted, groups included. The file
 * limit is what the connector's web session sends: a file over it is refused before it is copied.
 */
val INSTAGRAM = EngineConfig("not end-to-end encrypted", 25_000_000L, VoiceFormat.M4A)

/** The account's source. Logging in stays on the account's engine. */
fun instagramSource(api: EngineApi) = EngineSource(api, InstagramAccount.NETWORK, { "Instagram" }, INSTAGRAM)

/** The account's engine, with its own directory and database key. */
fun openInstagramEngine(context: Context, listener: (String) -> Unit): EngineApi {
    val dir = InstagramAccount.dir(context).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "${InstagramAccount.NETWORK}.key"), File(dir, "um.db"))
    try {
        return RealEngine(Mobile.openInstagram(dir.absolutePath, key, Listener { listener(it) }))
    } finally {
        key.fill(0)
    }
}

/** The source of the account, once it was added. Nothing opens for an account that was not. */
fun instagramSources(context: Context): List<((String) -> Unit) -> Source> =
    if (InstagramAccount.added(context)) listOf(Engine.instagramFactory(context)) else emptyList()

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
