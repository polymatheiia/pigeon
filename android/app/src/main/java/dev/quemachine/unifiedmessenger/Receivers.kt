package dev.quemachine.unifiedmessenger

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Under the 10 s a receiver is given. */
private const val GIVE_UP_MS = 8000L

/** How long a reply waits for the network to say whether it was sent. */
private const val ANSWER_WAIT_MS = 3000L

private const val RECONNECT = "reconnect"

fun reconnectUri(network: String): Uri = Uri.Builder().scheme("um").authority(RECONNECT).appendPath(network).build()

/** Connects once more, because the owner tapped. */
class ReconnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val network = intent.data?.takeIf { it.authority == RECONNECT }?.lastPathSegment ?: return
        val pending = goAsync()
        var finished = false
        val finish = Runnable {
            if (!finished) {
                finished = true
                pending.finish()
            }
        }
        val main = Handler(Looper.getMainLooper())
        main.postDelayed(finish, GIVE_UP_MS)
        Engine.call(context, { Engine.inbox(it).source(network).reconnect() }) {
            // Whether it worked shows in the state, with or without an event.
            Engine.notifier?.checkStops()
            finish.run()
        }
    }
}

/** Connects again after a restart of the phone or an update of the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            context.startForegroundService(Intent(context, EngineService::class.java))
        }
    }
}

/** Sends what was typed into a notification: once, and never again by itself. */
class ReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The target comes from the notification's own intent, never from what was typed.
        val key = chatKey(intent.data) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.REPLY)?.toString()
        if (text.isNullOrBlank()) return

        val pending = goAsync()
        var finished = false
        val finish = Runnable {
            if (!finished) {
                finished = true
                pending.finish()
            }
        }
        val main = Handler(Looper.getMainLooper())
        main.postDelayed(finish, GIVE_UP_MS)

        Engine.call(context, { api ->
            val source = Engine.inbox(api).source(key.network)
            fun newestIncoming() = runCatching { source.messages(key.id, 0).lastOrNull { !it.fromMe }?.id }.getOrNull()
            val before = newestIncoming()
            val id = source.send(key.id, text)
            Engine.inbox(api).sent(key)
            // The network answers after send returns, so a pending message gets a moment before it counts as unanswered.
            val deadline = SystemClock.elapsedRealtime() + ANSWER_WAIT_MS
            var status: String?
            while (true) {
                status = runCatching { source.messages(key.id, 0).firstOrNull { it.id == id }?.status }.getOrNull()
                if (status != "pending" || SystemClock.elapsedRealtime() >= deadline) break
                SystemClock.sleep(100)
            }
            // A message that came in meanwhile may not have been seen.
            val unseen = newestIncoming() != before
            // A reply reads the chat, as opening it does.
            if (status == "sent" && !unseen) runCatching { source.markRead(key.id) }
            status to unseen
        }) { result ->
            Engine.notifier?.let { notifier ->
                result.fold(
                    { (status, unseen) ->
                        when (status) {
                            "sent" -> if (unseen) notifier.replyKept(key, text) else notifier.replySent(key, text)
                            "failed" -> notifier.replyFailed(key, text, "Not sent")
                            else -> notifier.replyFailed(key, text, "May not have been sent")
                        }
                    },
                    { notifier.replyFailed(key, text, "Not sent (${it.message ?: it})") },
                )
            }
            finish.run()
        }
    }
}
