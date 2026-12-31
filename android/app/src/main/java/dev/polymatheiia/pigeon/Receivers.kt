package dev.polymatheiia.pigeon

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

object ReceiverWork {
    /** Under the 10 s a receiver is given. */
    const val GIVE_UP_MS = 8000L

    /** Tests shorten it. */
    @Volatile var giveUpMs = GIVE_UP_MS
}

/**
 * Runs [work] after [BroadcastReceiver.onReceive] has returned, and lets the system go at the latest after the give-up:
 * a network that does not answer must not hold the receiver until the process is killed. [work] calls the finish it is
 * given when it is done; a throw ends it too.
 */
fun BroadcastReceiver.async(work: (finish: () -> Unit) -> Unit) {
    val pending = goAsync()
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
    Handler(Looper.getMainLooper()).postDelayed(finish, ReceiverWork.giveUpMs)
    try {
        work(finish)
    } catch (t: Throwable) {
        finish()
    }
}

/** How long a reply waits for the network to say whether it was sent. */
private const val ANSWER_WAIT_MS = 3000L

private const val RECONNECT = "reconnect"

fun reconnectUri(network: String): Uri = Uri.Builder().scheme("um").authority(RECONNECT).appendPath(network).build()

/** Connects once more, because the owner tapped. */
class ReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val network = intent.data?.takeIf { it.authority == RECONNECT }?.lastPathSegment ?: return
        async { finish ->
            Engine.call(context, { Engine.inbox(it).source(network).reconnect() }) {
                // Whether it worked shows in the state, with or without an event.
                Engine.notifier?.checkStops()
                finish()
            }
        }
    }
}

/** Connects again after a restart of the phone or an update of the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            runCatching { context.startForegroundService(Intent(context, EngineService::class.java)) }
        }
    }
}

/** Sends what was typed into a notification: once, and never again by itself. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The target comes from the notification's own intent, never from what was typed.
        val key = slotOf(intent.data) ?: return
        // A person's notification names the chat its first message came on; without one nothing is sent.
        val person = (key as? Slot.Person)?.id ?: 0L
        val to = if (key is Slot.Person) replyTarget(intent.data) ?: return else (key as Slot.Chat).key
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.REPLY)?.toString()
        if (text.isNullOrBlank()) return

        async { finish -> reply(context, key, to, person, text, finish) }
    }

    private fun reply(context: Context, key: Slot, to: ChatKey, person: Long, text: String, finish: () -> Unit) {
        Engine.call(context, { api ->
            val outcome = runCatching { sendReply(api, to, person, text) }
            // What the system shows after the reply, read here and not on the main thread: the owner may have swiped
            // the notification, whether the reply went out or not.
            outcome to Engine.notifier?.readSystem()
        }) { result ->
            Engine.notifier?.let { notifier ->
                result.getOrNull()?.second?.let(notifier::adopt)
                result.mapCatching { it.first.getOrThrow() }.fold(
                    { (status, unseen) ->
                        when (status) {
                            "sent" -> if (unseen) notifier.replyKept(key, text) else notifier.replySent(key, text)
                            "failed" -> notifier.replyFailed(key, text, context.getString(R.string.thread_not_sent), to.network)
                            else -> notifier.replyFailed(key, text, context.getString(R.string.notify_may_not_have_been_sent), to.network)
                        }
                    },
                    { notifier.replyFailed(key, text, context.getString(R.string.notify_not_sent, it.message ?: it), to.network) },
                )
            }
            finish()
        }
    }

    /** Sends the reply, and says how it ended: the message's status and whether something came in meanwhile. */
    private fun sendReply(api: EngineApi, to: ChatKey, person: Long, text: String): Pair<String?, Boolean> {
        val inbox = Engine.inbox(api)
        // The engine refuses a chat that is not the person's before anything is sent.
        if (person != 0L) api.checkReplyTarget(person, to.network, to.id)
        val source = inbox.source(to.network)
        val thread = ChatThread(listOf(to))
        fun newestIncoming(chat: ChatKey = to): String? = thread.newestIncoming(inbox, chat)
        val before = newestIncoming()
        // The person's other unread chats, as they were when the owner wrote: what comes into one meanwhile is unseen.
        val others: Map<ChatKey, String?> = if (person == 0L) emptyMap() else
            runCatching { inbox.rows(api).first.firstOrNull { it.personID == person } }.getOrNull()
                ?.members.orEmpty().filter { it.unread && it.key != to }.associate { it.key to newestIncoming(it.key) }
        thread.chats = listOf(to) + others.keys
        val id = source.send(to.id, text)
        Engine.inbox(api).sent(to)
        // The network answers after send returns, so a pending message gets a moment before it counts as unanswered.
        val deadline = SystemClock.elapsedRealtime() + ANSWER_WAIT_MS
        var status: String?
        while (true) {
            status = runCatching { source.sentStatus(to.id, id) }.getOrNull()
            if (status != "pending" || SystemClock.elapsedRealtime() >= deadline) break
            SystemClock.sleep(100)
        }
        // A text still pending has been handed to the radio, which may answer after this receiver is gone: the
        // SMS receivers say so if it fails. Called unsent here, the owner would send it a second time.
        if (status == "pending" && to.network == NetworkKind.SMS.id) status = "sent"
        // A message that came in meanwhile may not have been seen.
        val unseen = newestIncoming() != before
        // A reply reads the chat, as opening it does.
        if (status == "sent" && !unseen) {
            // Opening the thread reads every chat of the person, but a reply shows nothing new: the target is read,
            // and each other unread chat only if nothing came into it meanwhile.
            runCatching { thread.markRead(inbox, thread.chats, ifNothingNewSince = others) }
        }
        return status to unseen
    }
}
