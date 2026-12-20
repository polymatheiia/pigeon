package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.Intent
import android.net.Uri

/** One network a person can be called on: the official app that does it, and what opens it. [intent] is null while the app is not installed. */
data class CallOption(val network: String, val label: String, val chat: Chat, val packageName: String, val installed: Boolean, val intent: Intent?)

/**
 * The official apps a call goes to, and how each is opened at a person. Nothing in here has been tried on a phone:
 * every intent is a best guess (UNVERIFIED), to be tried by hand on the owner's phone and corrected from what it does.
 */
object CallTargets {
    /** The packages of each network's official app, the usual one first. UNVERIFIED: the names are from memory, /e/OS may carry another build. */
    private val PACKAGES = mapOf(
        "telegram" to listOf("org.telegram.messenger", "org.telegram.messenger.web"),
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "messenger" to listOf("com.facebook.orca"),
        "instagram" to listOf("com.instagram.android"),
    )

    val defaultInstalled: (Context, String) -> Boolean = { context, pkg ->
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }

    /** Whether an app is on the phone. Tests replace it. */
    @Volatile var installed: (Context, String) -> Boolean = defaultInstalled

    /** The networks that have an official app to call on. */
    fun hasApp(network: String) = app(network) in PACKAGES

    /** The official app a network's chats belong to: both WhatsApp accounts ("whatsapp1", "whatsapp2") are WhatsApp's. */
    private fun app(network: String) = if (network.startsWith("whatsapp")) "whatsapp" else network

    /**
     * The networks of [chats] that have an app to call on, the one whose chat spoke last first. A network that is not
     * in [PACKAGES] is left out: there is nothing to open for it.
     */
    fun options(context: Context, chats: List<Chat>, labels: Map<String, String>): List<CallOption> =
        chats.filter { hasApp(it.key.network) }
            .groupBy { it.key.network }
            .map { (network, own) ->
                val newest = own.maxByOrNull { it.lastActivityMS }!!
                val packages = PACKAGES.getValue(app(network))
                val present = packages.firstOrNull { installed(context, it) }
                CallOption(
                    network, labels[network] ?: networkLabel(network), newest, present ?: packages.first(), present != null,
                    present?.let { intentFor(context, newest, it) },
                )
            }
            .sortedByDescending { it.chat.lastActivityMS }

    /**
     * What opens the app at the person. UNVERIFIED, every line:
     *  - Telegram: `tg://user?id=<id>`, the chat id of a private chat being the user's id. Opens the profile, from which a call
     *    can be started; whether it opens a call directly is not known.
     *  - WhatsApp: `https://wa.me/<digits>` opens the chat with that number (a chat, not a call). Without a number, the app.
     *  - Messenger and Instagram: the ids this app has for a chat are not the apps' own, so no link can name the person: the app opens.
     */
    private fun intentFor(context: Context, chat: Chat, pkg: String): Intent? = when (app(chat.key.network)) {
        "telegram" -> chat.key.id.toLongOrNull()?.let { view("tg://user?id=$it", pkg) }
        "whatsapp" -> chat.phone.filter { it.isDigit() }.takeIf { it.isNotEmpty() }?.let { view("https://wa.me/$it", pkg) }
        else -> null
    } ?: context.packageManager.getLaunchIntentForPackage(pkg) ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)

    private fun view(link: String, pkg: String) = Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(pkg)
        .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/**
 * Who the owner asked to be called on a network always, one per person. On this phone only (not in a backup, not an
 * app setting): the choice follows the person's id here.
 */
class CallChoices(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun get(person: Long): String? = prefs.getString(key(person), null)

    fun set(person: Long, network: String) = prefs.edit().putString(key(person), network).apply()

    fun forget(person: Long) = prefs.edit().remove(key(person)).apply()

    fun clear() = prefs.edit().clear().apply()

    private fun key(person: Long) = "person$person"

    companion object {
        const val FILE = "call_choice"
    }
}
