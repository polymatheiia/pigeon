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
private const val REACTIONS = "reactions"
private const val GROUP = "chats"
private const val STOPPED = "stopped"
private const val MAX_LINES = 25
private const val UNSENT = "unsent"

// Android drops, without a word, updates that come faster than about 5 a second.
private const val UPDATE_GAP_MS = 250L

fun chatUri(key: ChatKey): Uri =
    Uri.Builder().scheme("um").authority("chat").appendPath(key.network).appendPath(key.id).build()

/** The network a person's notification is under: its "chat" is the person, whichever network a message came on. */
internal const val PERSON_SLOT = "person"

/** The chat that a reply from a person's notification goes to, fixed when the notification was first posted. */
fun replyTarget(uri: Uri?): ChatKey? {
    val network = uri?.getQueryParameter("n")?.takeIf { it.isNotEmpty() } ?: return null
    val id = uri.getQueryParameter("c")?.takeIf { it.isNotEmpty() } ?: return null
    return ChatKey(network, id)
}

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

    /**
     * Where a reply from each person's notification goes: the chat of its first message, kept while the
     * notification stays. A later message on another network updates the text, not this: a reply that was
     * half typed would otherwise change where it goes under the owner's fingers.
     */
    private val replyTo = mutableMapOf<ChatKey, ChatKey>()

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
    private class Changed(val key: ChatKey, val messageID: String, val page: List<Message>, val reaction: Boolean = false)

    /** A new reaction to the owner's message; the message is null when it is older than the page that was read. */
    private class Reacted(val chat: Chat, val event: SourceEvent, val message: Message?)

    /** Chats whose notification says only that someone reacted: it is not unread, so it is not taken away as read. */
    private val reactionOnly = mutableSetOf<ChatKey>()

    /** chats has no entry for a network that could not be asked. */
    private class Seen(
        val labels: Map<String, String>,
        val chats: Map<String, Map<ChatKey, Chat>>,
        val arrived: Pair<Chat, Message>?,
        val changed: Changed?,
        /** The people with more than one chat, by the slot their notification is under. */
        val people: Map<ChatKey, PersonRow>,
        val reacted: Reacted? = null,
        /** Chats put off: no notification, mentions and reactions included. */
        val snoozed: Set<ChatKey> = emptySet(),
        /** False when the engine could not say who the people are: a person's notification is then neither judged read nor moved. */
        val peopleKnown: Boolean = true,
    ) {
        /** The notification a chat belongs to: its person's if it has more than one chat, its own otherwise. */
        fun slot(key: ChatKey): ChatKey =
            people.entries.firstOrNull { (_, row) -> row.members.any { it.key == key } }?.key ?: key
    }

    init {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            // A reaction does not make a sound or a vibration, whichever way it is posted.
            NotificationChannel(REACTIONS, "Reactions", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            },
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
        // A reaction nobody has to hear about changes only what the thread shows, unless a line says it.
        val prefix = reactionLinePrefix(event.messageID)
        val silent = (event.type == "message" || event.type == "reaction") && !event.notify
        // In the chat's notification or in its person's, which holds lines of several chats.
        val shownNow = lines.values.any { shown -> shown.any { it.id == event.messageID || it.id.startsWith(prefix) } }
        if (silent && message !in arriving && !shownNow) return
        if (event.type == "message" && event.notify) arriving.add(message)
        Engine.read(context, { api -> look(api, Engine.inbox(api), event) }) { result ->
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
            .addAction(replyAction(key, replyTo[key], replyTo[key]?.let { labels[it.network] ?: networkLabel(it.network) }))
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
        replyTo.remove(key)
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

    private fun look(api: EngineApi, inbox: Inbox, event: SourceEvent): Seen {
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
        val changed = event.takeIf { (it.type == "message" || it.type == "reaction") && !it.notify }
            ?.let { Changed(it.key, it.messageID, inbox.source(it.key.network).messages(it.key.id, 0), it.type == "reaction") }
        val reacted = event.takeIf { it.type == "reaction" && it.notify }?.let { news ->
            chats[news.key.network]?.get(news.key)?.let { chat ->
                Reacted(chat, news, inbox.source(news.key.network).messages(news.key.id, 0).firstOrNull { it.id == news.messageID })
            }
        }
        val found = runCatching { inbox.rowsKnown(api) }.getOrNull()
        val people = (found?.takeIf { it.third }?.first ?: emptyList())
            .filter { it.personID != 0L && it.members.size > 1 && !it.request }
            .associateBy { ChatKey(PERSON_SLOT, it.personID.toString()) }
        val snoozed = inbox.organise().snoozed.filterValues { !it.second }.keys
        return Seen(inbox.sources.associate { it.network to it.label }, chats, arrived, changed, people, reacted, snoozed, found?.third == true)
    }

    private fun update(seen: Seen) {
        labels.putAll(seen.labels)
        seen.arrived?.let { (chat, message) ->
            // Muted is per network: another network of the same person still notifies.
            val shown = chat.key == Engine.onScreen || chat.key in Engine.onScreenPerson
            if (chat.unread && !chat.muted && !chat.request && !chat.archived && !shown && chat.key !in seen.snoozed) post(chat, message, seen)
        }
        seen.changed?.let {
            val chat = seen.chats[it.key.network]?.get(it.key)
            reviseReactions(it, chat, seen)
            if (!it.reaction) revise(it, chat, seen)
        }
        seen.reacted?.let { react(it, seen) }
        removeRead(seen)
    }

    /** An edited message is shown as it is now, and an unsent one no longer. */
    private fun revise(changed: Changed, chat: Chat?, seen: Seen) {
        val slot = seen.slot(changed.key)
        val shown = lines[slot] ?: return
        val index = shown.indexOfFirst { it.id == changed.messageID }
        if (index < 0) return
        val now = changed.page.firstOrNull { it.id == changed.messageID }
        // An unsent message is gone from here, whether the network leaves a line for it or not.
        if (now != null && !now.unsent) {
            if (now.body == shown[index].body) return
            shown[index] = now
        } else {
            // Older than the page is out of reach, which is not the same as gone.
            val first = changed.page.firstOrNull()
            if (first != null && shown[index].timestampMS < first.timestampMS) return
            shown.removeAt(index)
        }
        if (shown.isEmpty()) return drop(slot)
        // One that was swiped away stays away.
        if (chat != null && shown(slot) != null) render(slot, chat, quiet = true, seen)
    }

    private fun reactionLinePrefix(messageID: String) = "reaction|$messageID|"

    /**
     * Says that someone reacted to the owner's message, in that chat's notification and without a sound. Not for a
     * muted chat or a request, nor for the one on screen. It does not make the chat unread.
     */
    private fun react(reacted: Reacted, seen: Seen) {
        val chat = reacted.chat
        if (chat.muted || chat.request || chat.key == Engine.onScreen || chat.key in Engine.onScreenPerson || chat.key in seen.snoozed) return
        val event = reacted.event
        // Under the person's notification when the chat has one, as messages are.
        val slot = seen.slot(chat.key)
        if (slot in seen.people) { if (shown(slot) == null) replyTo.remove(slot); replyTo.putIfAbsent(slot, chat.key) }
        val who = event.name.ifEmpty { chat.name.ifEmpty { "Someone" } }
        val text = reactionText(who, event.emoji, reacted.message)
        val line = Message(
            reactionLinePrefix(event.messageID) + event.emoji + "|" + who, who, text, "", System.currentTimeMillis(), false,
        )
        val fresh = shown(slot) == null && lines[slot].isNullOrEmpty()
        val shownLines = lines.getOrPut(slot) { mutableListOf() }
        shownLines.removeAll { it.id == line.id }
        shownLines.add(line)
        shownLines.sortBy { it.timestampMS }
        while (shownLines.size > MAX_LINES) shownLines.removeAt(0)
        names[slot] = seen.people[slot]?.name ?: chat.name
        if (fresh && !chat.unread) reactionOnly.add(slot)
        // New in the reactions channel, which is silent; an update of a posted one only alerts once.
        render(slot, chat, quiet = true, seen, channel = if (shown(slot) == null) REACTIONS else CHANNEL)
    }

    /** The words of a reaction line: who reacted, with what, and to what the message says now. */
    private fun reactionText(who: String, emoji: String, message: Message?): String {
        val original = message?.takeIf { !it.unsent }
        val about = original?.body?.ifEmpty { original.media?.name }?.takeIf { it.isNotEmpty() } ?: "a message"
        return "$who reacted $emoji to: ${about.take(REACTION_QUOTE)}"
    }

    /**
     * A reaction that was taken back, or whose message is gone, is no longer said, and one whose message was edited
     * says what it says now: the old words are not kept.
     */
    private fun reviseReactions(changed: Changed, chat: Chat?, seen: Seen) {
        val slot = seen.slot(changed.key)
        val shown = lines[slot] ?: return
        val prefix = reactionLinePrefix(changed.messageID)
        val ours = shown.filter { it.id.startsWith(prefix) }
        if (ours.isEmpty()) return
        val now = changed.page.firstOrNull { it.id == changed.messageID }
        // A message older than a full page is out of reach, which is not the same as gone.
        if (now == null && changed.page.size >= PAGE) return
        var edited = false
        for (line in ours) {
            val emoji = line.id.removePrefix(prefix).substringBeforeLast('|')
            val who = line.id.substringAfterLast('|')
            val kept = now != null && !now.unsent && (!changed.reaction || now.reactions.any { it.emoji == emoji && it.count > 0 })
            val index = shown.indexOf(line)
            if (!kept) {
                shown.removeAt(index)
                edited = true
            } else {
                val text = reactionText(who, emoji, now)
                if (text != line.body) {
                    shown[index] = line.copy(body = text)
                    edited = true
                }
            }
        }
        if (!edited) return
        if (shown.isEmpty()) return drop(slot)
        if (chat != null && shown(slot) != null) render(slot, chat, quiet = true, seen)
    }

    /** Also removes what an earlier process posted. */
    private fun removeRead(seen: Seen) {
        val chats = seen.chats
        // Opened, a chat has been seen, reactions and all.
        reactionOnly.removeAll { key ->
            val open = key == Engine.onScreen || key in Engine.onScreenPerson ||
                seen.people[key]?.members?.any { it.key in Engine.onScreenPerson } == true
            open.also { if (it) cancel(key) }
        }
        val shown = manager.activeNotifications
            .filter { it.id == CHAT_NOTIFICATION }
            .mapNotNull { chatKey(Uri.parse(it.tag)) }
            .toSet() + lines.keys + waiting.keys
        val read = shown.filter { key ->
            if (key in reactionOnly) return@filter false
            if (key.network == PERSON_SLOT) {
                if (!seen.peopleKnown) return@filter false
                // Read when none of the person's chats is unread, or the person has no more than one chat now.
                seen.people[key]?.let { row -> row.members.none { it.unread && !it.archived } } != false
            } else {
                chats[key.network]?.let { it[key]?.unread != true } == true
            }
        }
        read.forEach(::cancel)
        if (read.isNotEmpty() && read.size == shown.size) manager.cancel(SUMMARY)
    }

    private fun post(chat: Chat, message: Message, seen: Seen) {
        val slot = seen.slot(chat.key)
        val row = seen.people[slot]
        names[slot] = row?.name ?: chat.name
        // Fixed by the first message of a notification, until it goes.
        if (row != null && shown(slot) == null) replyTo.remove(slot)
        if (row != null) replyTo.putIfAbsent(slot, chat.key)
        val shown = lines.getOrPut(slot) { mutableListOf() }
        // A new message makes the chat unread, and it is read as any other.
        reactionOnly.remove(slot)
        shown.removeAll { it.id == message.id }
        shown.add(message.copy(chat = chat.key))
        shown.sortBy { it.timestampMS }
        while (shown.size > MAX_LINES) shown.removeAt(0)
        render(slot, chat, quiet = false, seen)
    }

    private fun render(slot: ChatKey, chat: Chat, quiet: Boolean, seen: Seen, channel: String = CHANNEL) {
        val row = seen.people[slot]
        val name = row?.name ?: chat.name
        val style = Notification.MessagingStyle(person("You"))
        if (chat.isGroup) {
            style.isGroupConversation = true
            style.conversationTitle = chat.name
        }
        for (line in lines.getValue(slot)) {
            val sender = if (line.fromMe) null else person(line.senderName.ifEmpty { name.ifEmpty { "?" } })
            style.addMessage(line.body, line.timestampMS, sender)
        }
        val target = replyTo[slot]
        val notification = builder(channel)
            .setStyle(style)
            .setContentIntent(open(slot, name, row))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .addAction(replyAction(slot, target, target?.let { labels[it.network] ?: networkLabel(it.network) }))
            .setOnlyAlertOnce(quiet)
            // Which account the message came to, where there is more than one. A person's names every network of the lines.
            .apply {
                if (row != null) {
                    setSubText(lines.getValue(slot).mapNotNull { it.chat?.network }.distinct().joinToString(", ") { labels[it] ?: networkLabel(it) })
                } else if (chat.key.network != "messenger") {
                    labels[chat.key.network]?.let { setSubText(it) }
                }
            }
            .build()
        shown(slot)?.extras?.getCharSequence(UNSENT)?.let { notification.extras.putCharSequence(UNSENT, it) }
        publish(slot, notification)
    }

    private fun person(name: String) = Person.Builder().setName(name).build()

    // In both intents the URI keeps one chat's from being taken for another's.
    private fun open(key: ChatKey, name: String, row: PersonRow? = null) = PendingIntent.getActivity(
        context,
        0,
        (if (row != null) ThreadActivity.personIntent(context, row) else ThreadActivity.intent(context, key, name))
            .setData(chatUri(key)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** [target] is where a person's reply goes, and [label] its network, which the action names. */
    private fun replyAction(key: ChatKey, target: ChatKey? = null, label: String? = null): Notification.Action {
        val data = chatUri(key).buildUpon().apply {
            if (target != null) appendQueryParameter("n", target.network).appendQueryParameter("c", target.id)
        }.build()
        val send = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReplyReceiver::class.java).setData(data),
            // Mutable so that the typed text can be added; explicit, so it goes nowhere else.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (label != null) "Reply on $label" else "Reply"
        return Notification.Action.Builder(Icon.createWithResource(context, android.R.drawable.ic_menu_send), title, send)
            .addRemoteInput(RemoteInput.Builder(REPLY).setLabel(title).build())
            .build()
    }

    private fun builder(channel: String = CHANNEL) = Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.stat_notify_chat)
        .setGroup(GROUP)

    companion object {
        const val REACTION_QUOTE = 60

        /** The engine's page: a message that is not in a full newest page may only be older. */
        const val PAGE = 50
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
