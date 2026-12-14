package dev.quemachine.unifiedmessenger

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/** Under the 10 s a receiver is given. */
private const val GIVE_UP_MS = 8000L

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
            val id = source.send(key.id, text)
            // It has gone out: nothing from here on may say that it was not sent.
            val status = runCatching { source.messages(key.id, 0).firstOrNull { it.id == id }?.status }.getOrNull()
            // A reply reads the chat, as opening it does.
            if (status == "sent") runCatching { source.markRead(key.id) }
            status
        }) { result ->
            Engine.notifier?.let { notifier ->
                result.fold(
                    { status ->
                        when (status) {
                            "sent" -> notifier.replySent(key, text)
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
