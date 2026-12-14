package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

private const val CHANNEL = "messages"
private const val GROUP = "chats"
private const val STOPPED = "stopped"
private const val MAX_LINES = 25

// Android drops, without a word, updates that come faster than about 5 a second.
private const val UPDATE_GAP_MS = 250L

fun chatUri(key: ChatKey): Uri =
    Uri.Builder().scheme("um").authority("chat").appendPath(key.network).appendPath(key.id).build()

fun chatKey(uri: Uri?): ChatKey? {
    if (uri?.scheme != "um" || uri.authority != "chat") return null
    val (network, id) = uri.pathSegments.takeIf { it.size == 2 } ?: return null
    return ChatKey(network, id)
}

/** Says that messages arrived, and takes that back once they are read. Used on the main thread. */
class Notifier(context: Context) {
    private val context = context.applicationContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** What each chat's notification shows. */
    private val lines = mutableMapOf<ChatKey, MutableList<Message>>()
    private val names = mutableMapOf<ChatKey, String>()
    private var closed = false

    /** The newest version of each chat's notification that is still to be posted. */
    private val waiting = linkedMapOf<ChatKey, Notification>()
    private val main = Handler(Looper.getMainLooper())
    private val postNext = Runnable(::flush)
    private var nextAt = 0L

    /** chats has no entry for a network that could not be asked. */
    private class Seen(val chats: Map<String, Map<ChatKey, Chat>>, val arrived: Pair<Chat, Message>?)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            // No popup: it would cover the list's own Reconnect button.
            NotificationChannel(STOPPED, "Stopped connection", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun onEvent(event: SourceEvent) {
        if (event.type == "state") checkStops()
        Engine.read(context, { api -> look(Engine.inbox(api), event) }) { result ->
            if (!closed) result.onSuccess(::update)
        }
    }

    /** Says which networks have stopped, and takes it back for those that run. */
    fun checkStops() {
        Engine.read(context, { api -> Engine.inbox(api).sources.map { it to it.state() } }) { result ->
            if (!closed) result.onSuccess { states -> states.forEach { (source, state) -> showStop(source, state) } }
        }
    }

    private fun showStop(source: Source, state: SourceState) {
        val shown = manager.activeNotifications
            .firstOrNull { it.id == STATE_NOTIFICATION && it.tag == source.network }
        if (state.stopped == "") {
            if (shown != null) manager.cancel(source.network, STATE_NOTIFICATION)
            return
        }
        val text = if (state.reconnectable) {
            "${source.label} stopped, tap to reconnect"
        } else {
            "${source.label} stopped: ${state.stopped}. Check the account."
        }
        // Said once: repeating it would only make noise.
        if (shown?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == text) return
        val tap = if (state.reconnectable) {
            PendingIntent.getBroadcast(
                context,
                0,
                Intent(context, ReconnectReceiver::class.java).setData(reconnectUri(source.network)),
                PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            // An account warning is never retried: the list shows why.
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, ChatListActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        }
        manager.notify(
            source.network,
            STATE_NOTIFICATION,
            Notification.Builder(context, STOPPED)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Unified messenger")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .build(),
        )
    }

    /** The reply went out, which reads the chat. */
    fun replySent(key: ChatKey, text: String) {
        // Android 15 and later hold a replied-to notification against cancel until it is updated.
        shown(key)?.let { manager.notify(chatUri(key).toString(), CHAT_NOTIFICATION, withLine(it, text, null)) }
        cancel(key)
        if (waiting.isEmpty() && manager.activeNotifications.none {
                it.id == CHAT_NOTIFICATION && it.tag != chatUri(key).toString()
            }
        ) {
            manager.cancel(SUMMARY)
        }
    }

    /** The reply went out, but the notification stays: something in it may be unseen. */
    fun replyKept(key: ChatKey, text: String) {
        val now = System.currentTimeMillis()
        // So that the next message does not take it away.
        lines[key]?.add(Message("reply-$now", "", text, "", now, true))
        shown(key)?.let { publish(key, withLine(it, text, null)) }
    }

    /** Says in the chat's notification that a reply did not go out, and keeps its text. */
    fun replyFailed(key: ChatKey, text: String, why: String) {
        val line = "$why: $text"
        val now = System.currentTimeMillis()
        // So that the next message does not take it away.
        lines[key]?.add(Message("reply-$now", "", line, "", now, false))
        val shown = shown(key)
        val name = shown?.extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: shown?.extras?.getCharSequence(Notification.EXTRA_TITLE)
            ?: names[key]
            ?: "Unified messenger"
        // It may be gone by now, and the failure has to be said all the same.
        val notification = shown ?: builder()
            .setStyle(Notification.MessagingStyle(person("You")))
            .setContentIntent(open(key, name.toString()))
            .addAction(replyAction(key))
            .build()
        // As if from the chat: the collapsed notification shows only what came in.
        publish(key, withLine(notification, line, person(name.toString())))
    }

    /** The chat's notification as it is, or is about to be. */
    private fun shown(key: ChatKey): Notification? = waiting[key] ?: manager.activeNotifications
        .firstOrNull { it.id == CHAT_NOTIFICATION && it.tag == chatUri(key).toString() }
        ?.notification

    /** The notification with one more line, and no sound for it. No sender means the owner. */
    private fun withLine(notification: Notification, line: String, sender: Person?): Notification {
        val builder = Notification.Builder.recoverBuilder(context, notification)
        (builder.style as Notification.MessagingStyle).addMessage(line, System.currentTimeMillis(), sender)
        return builder.setOnlyAlertOnce(true).build()
    }

    private fun publish(key: ChatKey, notification: Notification) {
        val idle = waiting.isEmpty()
        waiting[key] = notification
        if (idle) main.postAtTime(postNext, maxOf(nextAt, SystemClock.uptimeMillis()))
    }

    private fun flush() {
        val (key, notification) = waiting.entries.firstOrNull()?.toPair() ?: return
        waiting.remove(key)
        manager.notify(chatUri(key).toString(), CHAT_NOTIFICATION, notification)
        // Posted again, it would use up the allowance for nothing.
        if (manager.activeNotifications.none { it.id == SUMMARY }) {
            manager.notify(
                SUMMARY,
                builder().setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN).build(),
            )
        }
        nextAt = SystemClock.uptimeMillis() + UPDATE_GAP_MS
        if (waiting.isNotEmpty()) main.postAtTime(postNext, nextAt)
    }

    private fun cancel(key: ChatKey) {
        lines.remove(key)
        waiting.remove(key)
        manager.cancel(chatUri(key).toString(), CHAT_NOTIFICATION)
    }

    fun close() {
        closed = true
        main.removeCallbacks(postNext)
    }

    private fun look(inbox: Inbox, event: SourceEvent): Seen {
        val chats = mutableMapOf<String, Map<ChatKey, Chat>>()
        for (source in inbox.sources) {
            runCatching { source.chats() }.onSuccess { found -> chats[source.network] = found.associateBy { it.key } }
        }
        val arrived = chats[event.key.network]?.get(event.key)
            ?.takeIf { event.type == "message" && event.notify }
            ?.let { chat ->
                inbox.source(event.key.network).messages(event.key.id, 0)
                    .firstOrNull { it.id == event.messageID && !it.fromMe }
                    ?.let { chat to it }
            }
        return Seen(chats, arrived)
    }

    private fun update(seen: Seen) {
        seen.arrived?.let { (chat, message) ->
            if (chat.unread && !chat.muted && !chat.request && chat.key != Engine.onScreen) post(chat, message)
        }
        removeRead(seen.chats)
    }

    /** Also removes what an earlier process posted. */
    private fun removeRead(chats: Map<String, Map<ChatKey, Chat>>) {
        val shown = manager.activeNotifications
            .filter { it.id == CHAT_NOTIFICATION }
            .mapNotNull { chatKey(Uri.parse(it.tag)) }
            .toSet() + lines.keys + waiting.keys
        val read = shown.filter { key -> chats[key.network]?.let { it[key]?.unread != true } == true }
        read.forEach(::cancel)
        if (read.isNotEmpty() && read.size == shown.size) manager.cancel(SUMMARY)
    }

    private fun post(chat: Chat, message: Message) {
        names[chat.key] = chat.name
        val shown = lines.getOrPut(chat.key) { mutableListOf() }
        shown.removeAll { it.id == message.id }
        shown.add(message)
        shown.sortBy { it.timestampMS }
        while (shown.size > MAX_LINES) shown.removeAt(0)

        val style = Notification.MessagingStyle(person("You"))
        if (chat.isGroup) {
            style.isGroupConversation = true
            style.conversationTitle = chat.name
        }
        for (line in shown) {
            val sender = if (line.fromMe) null else person(line.senderName.ifEmpty { chat.name.ifEmpty { "?" } })
            style.addMessage(line.body, line.timestampMS, sender)
        }
        publish(
            chat.key,
            builder()
                .setStyle(style)
                .setContentIntent(open(chat.key, chat.name))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .addAction(replyAction(chat.key))
                .build(),
        )
    }

    private fun person(name: String) = Person.Builder().setName(name).build()

    // In both intents the URI keeps one chat's from being taken for another's.
    private fun open(key: ChatKey, name: String) = PendingIntent.getActivity(
        context,
        0,
        ThreadActivity.intent(context, key, name).setData(chatUri(key)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun replyAction(key: ChatKey): Notification.Action {
        val send = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReplyReceiver::class.java).setData(chatUri(key)),
            // Mutable so that the typed text can be added; explicit, so it goes nowhere else.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(context, android.R.drawable.ic_menu_send), "Reply", send)
            .addRemoteInput(RemoteInput.Builder(REPLY).setLabel("Reply").build())
            .build()
    }

    private fun builder() = Notification.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setGroup(GROUP)

    companion object {
        const val CHAT_NOTIFICATION = 2
        const val SUMMARY = 3
        const val STATE_NOTIFICATION = 4
        const val REPLY = "reply"
    }
}
