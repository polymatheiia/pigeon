package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.net.Uri

private const val CHANNEL = "messages"
private const val GROUP = "chats"
private const val MAX_LINES = 25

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
    private var closed = false

    /** chats has no entry for a network that could not be asked. */
    private class Seen(val chats: Map<String, Map<ChatKey, Chat>>, val arrived: Pair<Chat, Message>?)

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    fun onEvent(event: SourceEvent) {
        Engine.read(context, { api -> look(Engine.inbox(api), event) }) { result ->
            if (!closed) result.onSuccess(::update)
        }
    }

    fun close() {
        closed = true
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
            .toSet() + lines.keys
        val read = shown.filter { key -> chats[key.network]?.let { it[key]?.unread != true } == true }
        for (key in read) {
            lines.remove(key)
            manager.cancel(chatUri(key).toString(), CHAT_NOTIFICATION)
        }
        if (read.isNotEmpty() && read.size == shown.size) manager.cancel(SUMMARY)
    }

    private fun post(chat: Chat, message: Message) {
        val shown = lines.getOrPut(chat.key) { mutableListOf() }
        shown.removeAll { it.id == message.id }
        shown.add(message)
        shown.sortBy { it.timestampMS }
        while (shown.size > MAX_LINES) shown.removeAt(0)

        fun person(name: String) = Person.Builder().setName(name).build()
        val style = Notification.MessagingStyle(person("You"))
        if (chat.isGroup) {
            style.isGroupConversation = true
            style.conversationTitle = chat.name
        }
        for (line in shown) {
            style.addMessage(line.body, line.timestampMS, person(line.senderName.ifEmpty { chat.name.ifEmpty { "?" } }))
        }
        // The URI keeps one chat's intent from being taken for another's.
        val open = PendingIntent.getActivity(
            context,
            0,
            ThreadActivity.intent(context, chat.key, chat.name).setData(chatUri(chat.key)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            chatUri(chat.key).toString(),
            CHAT_NOTIFICATION,
            builder().setStyle(style).setContentIntent(open).setCategory(Notification.CATEGORY_MESSAGE).build(),
        )
        manager.notify(
            SUMMARY,
            builder().setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN).build(),
        )
    }

    private fun builder() = Notification.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setGroup(GROUP)

    companion object {
        const val CHAT_NOTIFICATION = 2
        const val SUMMARY = 3
    }
}
