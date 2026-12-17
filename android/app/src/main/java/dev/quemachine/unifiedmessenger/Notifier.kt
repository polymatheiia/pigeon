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
private const val UNSENT = "unsent"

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

    /** What each network is called, for the notifications of networks beside Messenger. */
    private val labels = mutableMapOf<String, String>()
    private var closed = false

    /** The newest version of each chat's notification that is still to be posted. */
    private val waiting = linkedMapOf<ChatKey, Notification>()
    private val main = Handler(Looper.getMainLooper())
    private val postNext = Runnable(::flush)
    private var nextAt = 0L

    /** New messages whose read has not answered yet. */
    private val arriving = mutableSetOf<Pair<ChatKey, String>>()

    /** The newest page of a chat, read because one of its shown messages changed. */
    private class Changed(val key: ChatKey, val messageID: String, val page: List<Message>)

    /** chats has no entry for a network that could not be asked. */
    private class Seen(
        val labels: Map<String, String>,
        val chats: Map<String, Map<ChatKey, Chat>>,
        val arrived: Pair<Chat, Message>?,
        val changed: Changed?,
        /** Chats put off: no notification, mentions and reactions included. */
        val snoozed: Set<ChatKey> = emptySet(),
    )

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
        // None of these can change what a notification says, and catching up is a flood of them.
        if (event.type == "send_status" || event.type == "progress") return
        val message = event.key to event.messageID
        val silent = event.type == "message" && !event.notify
        if (silent && message !in arriving && lines[event.key]?.any { it.id == event.messageID } != true) return
        if (event.type == "message" && event.notify) arriving.add(message)
        Engine.read(context, { api -> look(Engine.inbox(api), event) }) { result ->
            arriving.remove(message)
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
        drop(key)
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
        val earlier = shown?.extras?.getCharSequence(UNSENT)
        // As if from the chat: the collapsed notification shows only what came in.
        val failed = withLine(notification, line, person(name.toString()))
        failed.extras.putCharSequence(UNSENT, if (earlier == null) text else "$earlier\n$text")
        publish(key, failed)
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
        // Left behind, the next turn would let one post follow another too closely.
        if (waiting.isEmpty()) main.removeCallbacks(postNext)
        manager.cancel(chatUri(key).toString(), CHAT_NOTIFICATION)
    }

    /** Cancels one chat's notification, and the summary if it was the last. */
    private fun drop(key: ChatKey) {
        cancel(key)
        if (waiting.isEmpty() && manager.activeNotifications.none {
                it.id == CHAT_NOTIFICATION && it.tag != chatUri(key).toString()
            }
        ) {
            manager.cancel(SUMMARY)
        }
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
        val changed = event.takeIf { it.type == "message" && !it.notify }
            ?.let { Changed(it.key, it.messageID, inbox.source(it.key.network).messages(it.key.id, 0)) }
        val snoozed = inbox.organise().snoozed.filterValues { !it.second }.keys
        return Seen(inbox.sources.associate { it.network to it.label }, chats, arrived, changed, snoozed)
    }

    private fun update(seen: Seen) {
        labels.putAll(seen.labels)
        seen.arrived?.let { (chat, message) ->
            if (chat.unread && !chat.muted && !chat.request && chat.key != Engine.onScreen && chat.key !in seen.snoozed) {
                post(chat, message)
            }
        }
        seen.changed?.let { revise(it, seen.chats[it.key.network]?.get(it.key)) }
        removeRead(seen.chats)
    }

    /** An edited message is shown as it is now, and an unsent one no longer. */
    private fun revise(changed: Changed, chat: Chat?) {
        val shown = lines[changed.key] ?: return
        val index = shown.indexOfFirst { it.id == changed.messageID }
        if (index < 0) return
        val now = changed.page.firstOrNull { it.id == changed.messageID }
        if (now != null) {
            if (now.body == shown[index].body) return
            shown[index] = now
        } else {
            // Older than the page is out of reach, which is not the same as gone.
            val first = changed.page.firstOrNull()
            if (first != null && shown[index].timestampMS < first.timestampMS) return
            shown.removeAt(index)
        }
        if (shown.isEmpty()) return drop(changed.key)
        // One that was swiped away stays away.
        if (chat != null && shown(changed.key) != null) render(chat, quiet = true)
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
        render(chat, quiet = false)
    }

    private fun render(chat: Chat, quiet: Boolean) {
        val style = Notification.MessagingStyle(person("You"))
        if (chat.isGroup) {
            style.isGroupConversation = true
            style.conversationTitle = chat.name
        }
        for (line in lines.getValue(chat.key)) {
            val sender = if (line.fromMe) null else person(line.senderName.ifEmpty { chat.name.ifEmpty { "?" } })
            style.addMessage(line.body, line.timestampMS, sender)
        }
        val notification = builder()
            .setStyle(style)
            .setContentIntent(open(chat.key, chat.name))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .addAction(replyAction(chat.key))
            .setOnlyAlertOnce(quiet)
            // Which account the message came to, where there is more than one.
            .apply { if (chat.key.network != "messenger") labels[chat.key.network]?.let { setSubText(it) } }
            .build()
        shown(chat.key)?.extras?.getCharSequence(UNSENT)?.let { notification.extras.putCharSequence(UNSENT, it) }
        publish(chat.key, notification)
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

        /** What was typed into this chat's notification and did not go out. */
        fun unsentText(context: Context, key: ChatKey): CharSequence? = context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.id == CHAT_NOTIFICATION && it.tag == chatUri(key).toString() }
            ?.notification?.extras?.getCharSequence(UNSENT)
    }
}
