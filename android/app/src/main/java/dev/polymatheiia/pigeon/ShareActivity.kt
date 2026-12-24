package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.UUID

/** The most items one share takes. More is an error and nothing is copied or sent. */
internal const val MAX_SHARED = 10

/**
 * The longest text one share takes. The owner is shown all of it before it is sent, so a longer one
 * is refused instead of being shown in part.
 */
internal const val MAX_TEXT = 20_000

private const val TOKEN = "share"

/**
 * What another app shared, from its arrival to its end. It is kept for the whole process, apart from
 * the screen: a screen that is recreated finds it again by its token and shows where it is, and
 * cannot start it a second time. Only the main thread touches it.
 *
 * The files are copied at once, into the capture directory, because the permission the other app
 * gave to read them can lapse. Nothing is sent before the owner has chosen a chat and confirmed.
 */
internal class Share private constructor(val token: String, val text: String?) {
    enum class Phase { COPYING, READY, SENDING, DONE, FAILED }

    var phase = Phase.COPYING
        private set

    /** What went wrong, for the screen. */
    var error: String? = null
        private set

    /** The copies, in the order they were shared. Each one's name is a label and no more. */
    var items = emptyList<Prepared>()
        private set

    /** How many have been sent. */
    private var sent = 0
    private var target: ChatKey? = null
    private var discarded = false
    private val guard = CopyGuard(stallMS)

    /** The screen that shows it, if there is one. */
    var listener: (() -> Unit)? = null

    private val total get() = if (text != null) 1 else items.size

    /** What is shared, in a few words. */
    val label: String
        get() = when {
            text != null -> "this text"
            items.size == 1 -> items.single().name
            else -> "${items.size} items"
        }

    /** Everything that will be sent, for the owner to read before it is: all of the text, or each name. */
    val shown: String
        get() = text ?: items.joinToString("\n") { it.name }

    private fun changed() = listener?.invoke()

    private fun fail(message: String) {
        error = message
        phase = Phase.FAILED
        target?.let(Sending::release)
        items.drop(sent).forEach { Captures.drop(File(it.path)) }
        items = emptyList()
        changed()
    }

    private fun copy(app: Context, uris: List<Uri>) {
        Engine.call(app, { api ->
            // One budget for all of the items together.
            val limit = totalBytes ?: Engine.inbox(api).sources.maxOf { it.maxFileBytes }
            guard.budget(limit)
            val made = mutableListOf<Prepared>()
            try {
                uris.map { prepare(app, it, asFile = false, maxBytes = limit, guard = guard).also(made::add) }
            } catch (e: Throwable) {
                // Nothing is sent when one of them cannot be read: not even the ones that could.
                made.forEach { Captures.drop(File(it.path)) }
                throw e
            }
        }) { result ->
            result.fold({ copies ->
                if (discarded) {
                    copies.forEach { Captures.drop(File(it.path)) }
                } else {
                    items = copies
                    phase = Phase.READY
                    changed()
                }
            }, { fail(it.message ?: it.toString()) })
        }
    }

    enum class Started { YES, NOT_READY, BUSY }

    /**
     * Sends what was shared to the chat, once. NOT_READY if it is not at the point of being sent (a
     * second tap finds it so); BUSY if something else is being sent to this chat, and then it stays ready.
     */
    fun send(context: Context, chat: ChatKey): Started {
        if (phase != Phase.READY) return Started.NOT_READY
        if (!Sending.claim(chat)) return Started.BUSY
        target = chat
        phase = Phase.SENDING
        step(context.applicationContext, chat)
        changed()
        return Started.YES
    }

    /** One item at a time; the next goes only after the one before it has been copied and queued (its upload runs after that). */
    private fun step(app: Context, chat: ChatKey) {
        val index = sent
        val item = items.getOrNull(index)
        Engine.call(app, { api ->
            val source = Engine.inbox(api).source(chat.network)
            try {
                if (text != null) source.send(chat.id, text)
                else source.sendFile(chat.id, item!!.path, item.kind, item.mime, item.name, item.width, item.height, item.durationMS)
                Engine.inbox(api).sent(chat)
            } finally {
                item?.let { Captures.drop(File(it.path)) }
            }
        }) { result ->
            result.fold({
                sent++
                if (sent < total) return@fold step(app, chat)
                items = emptyList()
                Sending.release(chat)
                phase = Phase.DONE
                changed()
            }, { cause ->
                val said = cause.message ?: cause.toString()
                // The failed item's copy is gone already; fail() drops the ones that were not tried.
                val done = items.take(sent).joinToString { it.name }
                fail(
                    if (total == 1) said
                    else "Sent $sent of $total${if (sent > 0) " ($done)" else ""}. Stopped at ${items[index].name}: $said. The rest was not sent.",
                )
            })
        }
    }

    /** The owner left without sending, or is done: the copies that are left go. */
    fun discard() {
        discarded = true
        listener = null
        // A copy that is still reading is ended now, not when its read returns.
        guard.stop()
        items.drop(sent).forEach { Captures.drop(File(it.path)) }
        items = emptyList()
        all.remove(token)
    }

    companion object {
        private val all = mutableMapOf<String, Share>()

        /** How long a read may make no progress before the copy is given up. Tests make it short. */
        internal var stallMS = 30_000L

        /** In place of the largest limit of the networks. For tests. */
        internal var totalBytes: Long? = null

        fun find(token: String) = all[token]

        fun start(context: Context, uris: List<Uri>, text: String?): Share {
            val app = context.applicationContext
            val share = Share(UUID.randomUUID().toString(), text.takeIf { uris.isEmpty() })
            // A share that nobody is looking at any more gives way; one that is open, or being sent, does not.
            val others = all.values.toList()
            val open = others.any { it.phase == Phase.COPYING || it.phase == Phase.SENDING || (it.phase == Phase.READY && it.listener != null) }
            if (!open) others.filter { it.phase == Phase.READY }.forEach { it.discard() }
            all[share.token] = share
            when {
                open -> share.fail("Another share is still open. Finish or cancel it first.")
                text != null && uris.isEmpty() && text.length > MAX_TEXT ->
                    share.fail("That text is too long to share: at most $MAX_TEXT characters")
                uris.size > MAX_SHARED -> share.fail("That is too many items: at most $MAX_SHARED can be shared at once")
                // Our own files are not something another app can ask to have sent.
                uris.any { it.isOurs(app) } -> share.fail(UNREADABLE)
                uris.isNotEmpty() -> share.copy(app, uris)
                share.text != null -> share.phase = Phase.READY
                else -> share.fail("There is nothing to share")
            }
            return share
        }
    }
}

/**
 * True for a URI of our own provider, however it is written: the authority may carry user information
 * ("0@...") and capitals, and the system still finds the provider by it.
 */
private fun Uri.isOurs(context: Context): Boolean {
    val ours = "${context.packageName}.media".lowercase()
    return listOfNotNull(authority, encodedAuthority, host).any {
        it.substringAfterLast('@').substringBefore(':').lowercase() == ours
    }
}

class ShareState(
    val chats: List<Chat>,
    val labels: Map<String, String>,
    val failures: List<String>,
    /** Why each network is stopped, if it is. */
    val stopped: Map<String, String>,
)

/** Takes what another app shares, asks which chat it goes to, and sends it once the owner has said yes. */
class ShareActivity : Screen<ShareState>() {
    private lateinit var chats: ChatAdapter
    private var share: Share? = null
    private var data: ShareState? = null
    private var confirming: AlertDialog? = null

    /** True while the failures of loading the chats are what the screen's error says. */
    private var failuresShown = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        back.take()
        content(R.layout.share)
        chats = ChatAdapter(this)
        findViewById<ListView>(R.id.chats).apply {
            adapter = chats
            setOnItemClickListener { _, _, position, _ -> choose(chats.getItem(position)!!) }
        }

        if (state != null) {
            // Turned over, or brought back after the process was killed. It is not started again.
            share = state.getString(TOKEN)?.let(Share::find)
            if (share == null) {
                findViewById<TextView>(R.id.share_what).text = getString(R.string.thread_nothing_is_being_shared)
                showError(IllegalStateException(getString(R.string.thread_this_share_ended_when_the)))
                return
            }
        } else if (arrivedFresh()) {
            share = Share.start(this, sharedUris(), sharedText())
            // This screen has taken it up. Whatever happens to it, nothing in the intent is read again.
            setIntent(Intent(intent).apply { replaceExtras(Bundle()); clipData = null })
        } else {
            // Brought back from Recents: the share it carried was taken up or dropped long ago.
            finish()
            return
        }
        share!!.listener = ::render
        Pictures.listen(this) { chats.notifyDataSetChanged() }
        render()
    }

    private fun arrivedFresh() =
        intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 &&
            (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)

    @Suppress("DEPRECATION")
    private fun sharedUris(): List<Uri> = try {
        if (intent.action == Intent.ACTION_SEND) {
            listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM),
            )
        } else {
            (
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                ).orEmpty().filterNotNull()
        }
    } catch (e: RuntimeException) {
        // Extras that cannot be read are no share.
        emptyList()
    }

    private fun sharedText(): String? = try {
        // What is shown is what is sent, so the ends are trimmed once, here.
        intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: RuntimeException) {
        null
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(TOKEN, share?.token)
    }

    override fun onDestroy() {
        back.release()
        Pictures.unlisten(this)
        confirming?.dismiss()
        share?.let {
            it.listener = null
            // Leaving for good drops what is left of the copies. A turn of the screen does not.
            if (isFinishing && it.phase != Share.Phase.SENDING) it.discard()
        }
        super.onDestroy()
    }

    /** Back does nothing while the upload runs: the result would have nowhere to go. */
    private fun leave() {
        if (share?.phase != Share.Phase.SENDING) finish()
    }

    private val back = BackTaken(this, ::leave)

    /** What Android calls before 16, see [BackTaken]. */
    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("GestureBackNavigation") // from 16 on, back does it
    override fun onBackPressed() = leave()

    private fun render() {
        val share = share ?: return
        findViewById<TextView>(R.id.share_what).text = when (share.phase) {
            Share.Phase.COPYING -> getString(R.string.thread_getting_what_you_are_sharing)
            Share.Phase.READY -> getString(R.string.thread_choose_a_chat_to_send, share.label)
            Share.Phase.SENDING -> getString(R.string.thread_sending)
            Share.Phase.DONE -> getString(R.string.thread_sent)
            Share.Phase.FAILED -> getString(R.string.thread_not_sent)
        }
        findViewById<View>(R.id.chats).visibility = if (share.phase == Share.Phase.READY) View.VISIBLE else View.GONE
        when (share.phase) {
            Share.Phase.FAILED -> {
                failuresShown = false
                showError(IllegalStateException(share.error))
            }
            Share.Phase.DONE -> {
                Toast.makeText(applicationContext, getString(R.string.thread_sent), Toast.LENGTH_SHORT).show()
                finish()
            }
            else -> {}
        }
    }

    override fun load(inbox: Inbox, halted: String): ShareState {
        val (all, failures) = inbox.chats()
        return ShareState(
            all.filter { !it.request },
            inbox.sources.associate { it.network to it.label },
            failures,
            inbox.sources.associate { it.network to it.state().stopped },
        )
    }

    override fun show(data: ShareState) {
        this.data = data
        if (share?.phase != Share.Phase.FAILED) {
            if (data.failures.isNotEmpty()) {
                failuresShown = true
                showError(Exception(data.failures.joinToString("\n")))
            } else if (failuresShown) {
                failuresShown = false
                showError(null)
            }
        }
        chats.labels = data.labels
        chats.clear()
        chats.addAll(data.chats)
    }

    private fun choose(chat: Chat) {
        val share = share ?: return
        if (share.phase != Share.Phase.READY || blocked(chat)) return
        showError(null)
        confirming?.dismiss()
        confirming = AlertDialog.Builder(this)
            .setTitle(getString(R.string.thread_send_to, chat.name.ifEmpty { UNNAMED }))
            .setMessage(share.shown)
            .setPositiveButton(getString(R.string.send)) { _, _ -> sendTo(chat) }
            .setNegativeButton(getString(R.string.action_cancel)) { _, _ ->
                // Nothing is sent, and the copies go.
                share.discard()
                finish()
            }
            .showThemed()
    }

    /** True, with the reason on screen, if the chat's network does not send. */
    private fun blocked(chat: Chat): Boolean {
        val code = data?.stopped?.get(chat.key.network).orEmpty()
        if (code == "") return false
        failuresShown = false
        showError(IllegalStateException(Halts.headline(code, data?.labels?.get(chat.key.network) ?: networkLabel(chat.key.network))))
        return true
    }

    /** Sends once however often it is asked for. */
    internal fun sendTo(chat: Chat) {
        val share = share ?: return
        if (blocked(chat)) return
        failuresShown = false
        showError(null)
        if (share.send(applicationContext, chat.key) == Share.Started.BUSY) {
            showError(IllegalStateException(getString(R.string.thread_something_is_already_being_sent)))
        }
    }
}
