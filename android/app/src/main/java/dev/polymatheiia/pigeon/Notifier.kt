package dev.polymatheiia.pigeon

import android.app.Notification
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
private val MESSAGES_SPEC = LockScreen.Spec(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH)

// A reaction does not make a sound or a vibration, whichever way it is posted.
private val REACTIONS_SPEC = LockScreen.Spec(REACTIONS, "Reactions", NotificationManager.IMPORTANCE_LOW) { setSound(null, null); enableVibration(false) }

// No popup: it would cover the list's own Reconnect button.
private val STOPPED_SPEC = LockScreen.Spec("stopped", "Stopped connection", NotificationManager.IMPORTANCE_DEFAULT)
private const val GROUP = "chats"
private const val STOPPED = "stopped"
private const val MAX_LINES = 25

// Kept in a chat's notification, for when it has to be made quiet later: the networks of its lines, whether the news is a
// reaction, and whether it says that a reply did not go.
private const val NETWORKS = "networks"
private const val REACTION = "reaction"
private const val FAILED = "failed"

// Android drops, without a word, updates that come faster than about 5 a second.
private const val UPDATE_GAP_MS = 250L

fun chatUri(key: ChatKey): Uri =
    Uri.Builder().scheme("um").authority("chat").appendPath(key.network).appendPath(key.id).build()

/** What a notification is for: one chat, or one person, whichever network a message came on. */
sealed interface Slot {
    data class Chat(val key: ChatKey) : Slot
    data class Person(val id: Long) : Slot
}

/** The network a person's notification has in its address, which no chat has. */
private const val PERSON_NETWORK = "person"

private fun addressOf(slot: Slot): ChatKey = when (slot) {
    is Slot.Chat -> slot.key
    is Slot.Person -> ChatKey(PERSON_NETWORK, slot.id.toString())
}

fun slotUri(slot: Slot): Uri = chatUri(addressOf(slot))

fun slotOf(uri: Uri?): Slot? {
    val key = chatKey(uri) ?: return null
    return if (key.network == PERSON_NETWORK) key.id.toLongOrNull()?.let(Slot::Person) else Slot.Chat(key)
}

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

/**
 * That a text came, posted without the engine: no words and no sender. It has the tag of the thread's own
 * notification, so that there is only one.
 */
internal fun postSmsArrived(context: Context, key: ChatKey) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = LockScreen.channel(context, manager, MESSAGES_SPEC)
    val title = context.getString(R.string.notify_new_message)
    val address = slotUri(Slot.Chat(key))
    // A style of messages, as the engine's quiet ones: what is added to a notification later counts on it.
    val style = Notification.MessagingStyle(Person.Builder().setName(context.getString(R.string.notify_you)).build())
        .addMessage(title, System.currentTimeMillis(), Person.Builder().setName(title).build())
    val label = quietNetworkLabel(key.network, NetworkKind.SMS.label)
    val notification = LockScreen.protect(context, Notification.Builder(context, channel), channel, title)
        .setSmallIcon(R.drawable.ic_stat_pigeon)
        .setGroup(GROUP)
        .setStyle(style)
        .setSubText(label)
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setContentIntent(openList(context))
        .build()
    notification.extras.putCharSequence(NETWORKS, label)
    manager.notify(notificationTag(context, address), Notifier.CHAT_NOTIFICATION, notification)
}

/** A text the phone's store refused: it is kept, and the owner is told without its words. */
internal fun postSmsNotSaved(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = LockScreen.channel(context, manager, MESSAGES_SPEC)
    val title = context.getString(R.string.sms_not_saved)
    val notification = LockScreen.protect(context, Notification.Builder(context, channel), channel, title)
        .setSmallIcon(R.drawable.ic_stat_pigeon)
        .setContentTitle(title)
        .setContentIntent(openList(context))
        .setAutoCancel(true)
        .build()
    manager.notify(Notifier.SMS_NOT_SAVED, notification)
}

/** A text the phone would not send: the thread has it, with a retry. */
internal fun postSmsNotSent(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = LockScreen.channel(context, manager, MESSAGES_SPEC)
    val title = context.getString(R.string.sms_not_sent)
    val notification = LockScreen.protect(context, Notification.Builder(context, channel), channel, title)
        .setSmallIcon(R.drawable.ic_stat_pigeon)
        .setContentTitle(title)
        .setContentIntent(openList(context))
        .setAutoCancel(true)
        .build()
    manager.notify(Notifier.SMS_NOT_SENT, notification)
}

private fun openList(context: Context) =
    PendingIntent.getActivity(context, 0, Intent(context, ChatListActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

/** Says that messages arrived, and takes that back once they are read. Used on the main thread. */
class Notifier(context: Context) {
    private val context = context.applicationContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** What each notification shows. */
    private val lines = mutableMapOf<Slot, MutableList<Line>>()
    private val names = mutableMapOf<Slot, String>()

    /**
     * Where a reply from each person's notification goes: the chat of its first message, kept while the
     * notification stays. A later message on another network updates the text, not this: a reply that was
     * half typed would otherwise change where it goes under the owner's fingers.
     */
    private val replyTo = mutableMapOf<Slot, ChatKey>()

    /** Declared above the init block, whose thread uses it. */
    private val unsent = UnsentReplies(context)

    /** What each network is called, for the notifications of networks beside Messenger. */
    private val labels = mutableMapOf<String, String>()
    private var closed = false

    /** The ring of an incoming call: its events do not go through the chats' notifications. */
    val calls = CallRinger(this.context, manager)

    /** The newest version of each chat's notification that is still to be posted. */
    private val waiting = linkedMapOf<Slot, Notification>()
    private val main = Handler(Looper.getMainLooper())
    private val postNext = Runnable(::flush)
    private var nextAt = 0L

    /** A notification the system showed when it was last asked, or that this notifier posted since. */
    internal class Active(val id: Int, val tag: String?, val notification: Notification)

    /** What the system showed, read on a worker thread, and the changes made here since that read began. */
    internal class Fresh(val seq: Long, val list: List<Active>)

    private class Patch(val seq: Long, val id: Int, val tag: String?, val notification: Notification?)

    /**
     * The notifications that are shown, as of the last read of the system (one per burst of events, on the thread
     * that looks at the chats) and the posts and cancels made here since. Asking the system on the main thread is a
     * round trip to another process; the price is that a notification the owner swiped away is noticed at the next
     * burst, not at once.
     */
    private var active: List<Active> = emptyList()
    private val patches = ArrayDeque<Patch>()
    private val patchSeq = java.util.concurrent.atomic.AtomicLong()

    /** Reads the system. Never called on the main thread: [mainThreadReads] says so. */
    internal fun readSystem(): Fresh {
        if (Looper.myLooper() == Looper.getMainLooper()) mainThreadReads++
        val seq = patchSeq.get()
        return Fresh(seq, manager.activeNotifications.map { Active(it.id, it.tag, it.notification) })
    }

    /** Takes a read of the system in, with what was posted or cancelled while it was made. Main thread. */
    internal fun adopt(fresh: Fresh) {
        var list = fresh.list
        for (patch in patches) if (patch.seq > fresh.seq) list = withPatch(list, patch)
        active = list
        while (patches.size > MAX_PATCHES) patches.removeFirst()
    }

    private fun withPatch(list: List<Active>, patch: Patch): List<Active> {
        val rest = list.filterNot { it.id == patch.id && it.tag == patch.tag }
        return if (patch.notification == null) rest else rest + Active(patch.id, patch.tag, patch.notification)
    }

    private fun patch(id: Int, tag: String?, notification: Notification?) {
        val patch = Patch(patchSeq.incrementAndGet(), id, tag, notification)
        patches.addLast(patch)
        while (patches.size > MAX_PATCHES) patches.removeFirst()
        active = withPatch(active, patch)
    }

    private fun post(tag: String?, id: Int, notification: Notification) {
        manager.notify(tag, id, notification)
        patch(id, tag, notification)
    }

    private fun take(tag: String?, id: Int) {
        manager.cancel(tag, id)
        patch(id, tag, null)
    }

    /** New messages whose read has not answered yet. */
    private val arriving = mutableSetOf<Pair<ChatKey, String>>()

    /** What a message says in a notification: its words, or what it carries when it has none (an empty line would show nothing). */
    internal fun lineText(message: Message): String = message.body.ifEmpty {
        val media = message.media
        when (media?.kind) {
            null -> context.getString(R.string.hint_text)
            MediaKind.PHOTO -> context.getString(R.string.desc_photo)
            MediaKind.VIDEO -> context.getString(R.string.notify_video)
            MediaKind.VOICE -> context.getString(R.string.notify_voice_message)
            MediaKind.AUDIO -> context.getString(R.string.notify_audio)
            MediaKind.FILE -> media.name.ifEmpty { context.getString(R.string.thread_file) }
        }
    }

    /** One line of a notification: a message, or the saying that someone reacted to one. */
    private class Line(val message: Message, val reaction: Reacting? = null)

    /** Who reacted with what to which message; the line says it. */
    private data class Reacting(val messageID: String, val emoji: String, val who: String)

    /** The newest page of a chat, read because one of its shown messages changed. */
    private class Changed(val key: ChatKey, val messageID: String, val page: List<Message>, val reaction: Boolean = false)

    /** A new reaction to the owner's message; the message is null when it is older than the page that was read. */
    private class Reacted(val chat: Chat, val event: SourceEvent, val message: Message?)

    /** Chats whose notification says only that someone reacted: it is not unread, so it is not taken away as read. */
    private val reactionOnly = mutableSetOf<Slot>()

    /** chats has no entry for a network that could not be asked. */
    private class Seen(
        val labels: Map<String, String>,
        val chats: Map<String, Map<ChatKey, Chat>>,
        val arrived: Pair<Chat, Message>?,
        val changed: Changed?,
        /** The people with more than one chat, by the slot their notification is under. */
        val people: Map<Slot, PersonRow>,
        /** What the system showed when this was read. */
        val fresh: Fresh,
        val reacted: Reacted? = null,
        /** Chats put off: no notification, mentions and reactions included. */
        val snoozed: Set<ChatKey> = emptySet(),
        /** False when the engine could not say who the people are: a person's notification is then neither judged read nor moved. */
        val peopleKnown: Boolean = true,
    ) {
        /** The notification a chat belongs to: its person's if it has more than one chat, its own otherwise. */
        fun slot(key: ChatKey): Slot =
            people.entries.firstOrNull { (_, row) -> row.members.any { it.key == key } }?.key ?: Slot.Chat(key)
    }

    init {
        for (spec in listOf(MESSAGES_SPEC, REACTIONS_SPEC)) LockScreen.channel(context, manager, spec, mayShowText = false)
        LockScreen.channel(context, manager, STOPPED_SPEC, mayShowText = false)
        // What an earlier process posted, for the first thing that needs to know.
        Thread { runCatching { clearOldTags(); readSystem() }.onSuccess { fresh -> main.post { if (!closed) adopt(fresh) } } }.start()
    }

    fun onEvent(event: SourceEvent) {
        if (event.type == "call") {
            calls.onEvent(event)
            return
        }
        if (event.type == "state") checkStops()
        // None of these can change what a notification says, and catching up is a flood of them.
        if (event.type == "send_status" || event.type == "progress") return
        val message = event.key to event.messageID
        val silent = (event.type == "message" || event.type == "reaction") && !event.notify
        // In the chat's notification or in its person's, which holds lines of several chats.
        val shownNow = lines.values.any { shown -> shown.any { it.message.id == event.messageID || it.reaction?.messageID == event.messageID } }
        if (silent && message !in arriving && !shownNow) return
        if (event.type == "message" && event.notify) arriving.add(message)
        Engine.read(context, { api -> look(api, Engine.inbox(api), event) }) { result ->
            arriving.remove(message)
            if (!closed) result.onSuccess(::update)
        }
    }

    /** Says which networks have stopped, and takes it back for those that run. */
    fun checkStops() {
        Engine.read(context, { api -> readSystem() to Engine.inbox(api).sources.map { it to it.state() } }) { result ->
            if (!closed) result.onSuccess { (fresh, states) ->
                adopt(fresh)
                states.forEach { (source, state) -> showStop(source, state) }
            }
        }
    }

    private fun showStop(source: Source, state: SourceState) {
        val shown = active.firstOrNull { it.id == STATE_NOTIFICATION && it.tag == source.network }
        if (state.stopped == "") {
            if (shown != null) take(source.network, STATE_NOTIFICATION)
            return
        }
        val name = if (AppSettings(context).quietNotifications) quietNetworkLabel(source.network, source.label) else source.label
        val text = if (state.reconnectable) {
            context.getString(R.string.notify_stopped_tap_to_reconnect, name)
        } else {
            Halts.headline(state.stopped, name)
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
        post(
            source.network,
            STATE_NOTIFICATION,
            LockScreen.protect(context, Notification.Builder(context, STOPPED), STOPPED, context.getString(R.string.notify_connection_stopped))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.notify_pigeon))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .build(),
        )
    }

    private fun tagOf(slot: Slot) = notificationTag(context, slotUri(slot))

    private fun slotOfTag(tag: String?) = slotOf(notificationAddress(context, tag))

    /**
     * An earlier version's tags were the addresses themselves, phone numbers and all. Those notifications are taken
     * away, the words of a failed reply kept; the messages are still unread in the app.
     */
    private fun clearOldTags() {
        val numbered = setOf(CHAT_NOTIFICATION, CALL_NOTIFICATION) + OrganiseNotifier.IDS
        for (one in manager.activeNotifications) {
            val tag = one.tag ?: continue
            if (one.id !in numbered || notificationAddress(context, tag) != null) continue
            val words = one.notification.extras.getCharSequence("unsent")
            if (words != null && one.id == CHAT_NOTIFICATION) slotOf(Uri.parse(tag))?.let { unsent.add(it, words.toString()) }
            manager.cancel(tag, one.id)
        }
    }

    /** The reply went out, which reads the chat. */
    fun replySent(key: Slot, text: String) {
        // Android 15 and later hold a replied-to notification against cancel until it is updated.
        shown(key)?.let { post(tagOf(key), CHAT_NOTIFICATION, allowed(key, withLine(it, text, null))) }
        drop(key)
        unsent.remove(key)
    }

    /** The reply went out, but the notification stays: something in it may be unseen. */
    fun replyKept(key: Slot, text: String) {
        val now = System.currentTimeMillis()
        // So that the next message does not take it away.
        lines[key]?.add(Line(Message("reply-$now", "", text, "", now, true)))
        shown(key)?.let { publish(key, withLine(it, text, null)) }
    }

    /**
     * Says in the chat's notification that a reply did not go out, and keeps its text. [network] is where it was to go,
     * as the reply itself says: what this notifier remembers of a person's notification may be of a later one, or nothing.
     */
    fun replyFailed(key: Slot, text: String, why: String, network: String? = replyTo[key]?.network) {
        val line = "$why: $text"
        val now = System.currentTimeMillis()
        // So that the next message does not take it away.
        lines[key]?.add(Line(Message("reply-$now", "", line, "", now, false)))
        val shown = shown(key)
        val name = shown?.extras?.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: shown?.extras?.getCharSequence(Notification.EXTRA_TITLE)
            ?: names[key]
            ?: context.getString(R.string.notify_pigeon)
        // It may be gone by now, and the failure has to be said all the same.
        val made = shown == null
        val notification = shown ?: builder()
            .setStyle(Notification.MessagingStyle(person(context.getString(R.string.notify_you))))
            .setContentIntent(open(key, name.toString()))
            .addAction(replyAction(key, replyTo[key], replyTo[key]?.let { labels[it.network] ?: networkLabel(it.network) }))
            .build()
        // As if from the chat: the collapsed notification shows only what came in.
        val failed = withLine(notification, line, person(name.toString()))
        unsent.add(key, text, network)
        failed.extras.putBoolean(FAILED, true)
        if (made) (replyTo[key] ?: (key as? Slot.Chat)?.key)?.let { failed.extras.putCharSequence(NETWORKS, quietLabel(it.network)) }
        publish(key, failed)
    }

    /** The chat's notification as it is, or is about to be. */
    private fun shown(key: Slot): Notification? = waiting[key] ?: active
        .firstOrNull { it.id == CHAT_NOTIFICATION && it.tag == tagOf(key) }
        ?.notification

    /** The notification with one more line, and no sound for it. No sender means the owner. */
    private fun withLine(notification: Notification, line: String, sender: Person?): Notification {
        val builder = Notification.Builder.recoverBuilder(context, notification)
        (builder.style as Notification.MessagingStyle).addMessage(line, System.currentTimeMillis(), sender)
        return builder.setOnlyAlertOnce(true).build()
    }

    private fun publish(key: Slot, notification: Notification) {
        val idle = waiting.isEmpty()
        waiting[key] = allowed(key, notification)
        if (idle) main.postAtTime(postNext, maxOf(nextAt, SystemClock.uptimeMillis()))
    }

    private fun quietLabel(network: String) = quietNetworkLabel(network, labels[network] ?: networkLabel(network))

    /**
     * What may be shown of a chat's notification: unless the owner asked for more, only that something came, and on
     * which network.
     */
    private fun allowed(key: Slot, notification: Notification): Notification {
        if (!AppSettings(context).quietNotifications) return notification
        val old = notification.extras
        val networks = old.getCharSequence(NETWORKS) ?: (key as? Slot.Chat)?.let { quietLabel(it.key.network) }
            ?: old.getCharSequence(Notification.EXTRA_SUB_TEXT)
        val title = context.getString(
            when {
                old.getBoolean(FAILED) -> R.string.notify_may_not_have_been_sent
                old.getBoolean(REACTION) -> R.string.notify_new_reaction
                else -> R.string.notify_new_message
            },
        )
        // The style stays one of messages: what is added to a notification later counts on it.
        val style = Notification.MessagingStyle(person(context.getString(R.string.notify_you)))
            // A message's title is its sender's name, so the sender is called what the title says.
            .addMessage(title, notification.`when`, person(title))
        // No action: nothing is sent from a notification that does not say to whom. The tap opens the chat.
        val quiet = builder(if (notification.channelId.startsWith(REACTIONS)) REACTIONS else CHANNEL, title)
            .setStyle(style)
            .setSubText(networks)
            .setContentIntent(notification.contentIntent)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            .build()
        quiet.extras.putCharSequence(NETWORKS, networks)
        for (mark in listOf(REACTION, FAILED)) quiet.extras.putBoolean(mark, old.getBoolean(mark))
        return quiet
    }

    /** The text was turned off: what is shown already says no more than what comes after it. */
    fun quieten() = Engine.read(context, { readSystem() }) { result ->
        if (closed) return@read
        result.onSuccess(::adopt)
        for (one in active.filter { it.id == CHAT_NOTIFICATION }) {
            val slot = slotOfTag(one.tag) ?: continue
            publish(slot, Notification.Builder.recoverBuilder(context, waiting[slot] ?: one.notification).setOnlyAlertOnce(true).build())
        }
        for (slot in waiting.keys.toList()) waiting[slot] = allowed(slot, waiting.getValue(slot))
        // A call has the same number as a reminder, and its own address.
        val (ringing, timers) = active.filter { it.id == CALL_NOTIFICATION || it.id in OrganiseNotifier.IDS }
            .partition { notificationAddress(context, it.tag)?.authority == "call" }
        ringing.forEach(calls::quieten)
        // A reminder or a scheduled message is said once and not again: it is in the app.
        for (one in timers) take(one.tag, one.id)
        // A stopped connection's notice may name an account by its phone number: it is said again without it.
        checkStops()
    }

    private fun flush() {
        val (key, notification) = waiting.entries.firstOrNull()?.toPair() ?: return
        waiting.remove(key)
        post(tagOf(key), CHAT_NOTIFICATION, notification)
        // Posted again, it would use up the allowance for nothing.
        if (active.none { it.id == SUMMARY }) {
            post(
                null,
                SUMMARY,
                builder().setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN).build(),
            )
        }
        nextAt = SystemClock.uptimeMillis() + UPDATE_GAP_MS
        if (waiting.isNotEmpty()) main.postAtTime(postNext, nextAt)
    }

    private fun cancel(key: Slot) {
        lines.remove(key)
        replyTo.remove(key)
        waiting.remove(key)
        // Left behind, the next turn would let one post follow another too closely.
        if (waiting.isEmpty()) main.removeCallbacks(postNext)
        take(tagOf(key), CHAT_NOTIFICATION)
    }

    /** Cancels one chat's notification, and the summary if it was the last. */
    private fun drop(key: Slot) {
        cancel(key)
        if (waiting.isEmpty() && active.none {
                it.id == CHAT_NOTIFICATION && it.tag != tagOf(key)
            }
        ) {
            take(null, SUMMARY)
        }
    }

    /**
     * The network was logged out of: nothing may show what its chats said. A person's notification goes too if it has a
     * line of that network, began with it, or an earlier process posted it: which networks its lines are from is not known.
     */
    fun forget(network: String) {
        Engine.read(context, { readSystem() }) { result ->
            if (closed) return@read
            result.onSuccess(::adopt)
            take(network, STATE_NOTIFICATION)
            unsent.forget(network)
            for (one in active.filter { OrganiseNotifier.isOf(context, it, network) }) take(one.tag, one.id)
            val shown = active.filter { it.id == CHAT_NOTIFICATION }.mapNotNull { slotOfTag(it.tag) }.toSet() + lines.keys + waiting.keys
            for (slot in shown) {
                val its = when (slot) {
                    is Slot.Chat -> slot.key.network == network
                    is Slot.Person -> replyTo[slot].let { it == null || it.network == network } ||
                        lines[slot]?.any { it.message.chat?.network == network } == true
                }
                if (its) drop(slot)
            }
        }
    }

    fun close() {
        closed = true
        calls.close()
        main.removeCallbacks(postNext)
    }

    private fun look(api: EngineRegistry, inbox: Inbox, event: SourceEvent): Seen {
        // The system is asked here, off the main thread, once for the event: update() works from this answer.
        val fresh = readSystem()
        val chats = mutableMapOf<String, Map<ChatKey, Chat>>()
        for (source in inbox.sources) {
            runCatching { inbox.chatsOf(source.network) }.onSuccess { found -> chats[source.network] = found.associateBy { it.key } }
        }
        val arrived = chats[event.key.network]?.get(event.key)
            ?.takeIf { event.type == "message" && event.notify }
            ?.let { chat ->
                inbox.source(event.key.network).arrived(event.key.id, event.messageID)
                    ?.takeIf { !it.fromMe }
                    ?.let { chat to it }
            }
        val changed = event.takeIf { (it.type == "message" || it.type == "reaction") && !it.notify }
            ?.let { Changed(it.key, it.messageID, inbox.source(it.key.network).messages(it.key.id, 0), it.type == "reaction") }
        val reacted = event.takeIf { it.type == "reaction" && it.notify }?.let { news ->
            chats[news.key.network]?.get(news.key)?.let { chat ->
                Reacted(chat, news, inbox.source(news.key.network).arrived(news.key.id, news.messageID))
            }
        }
        val found = runCatching { inbox.rowsKnown(api) }.getOrNull()
        val people: Map<Slot, PersonRow> = (found?.takeIf { it.third }?.first ?: emptyList())
            .filter { it.personID != 0L && it.members.size > 1 && !it.request }
            .associateBy { Slot.Person(it.personID) }
        val snoozed = inbox.organise().snoozed.filterValues { !it.second }.keys
        return Seen(inbox.sources.associate { it.network to it.label }, chats, arrived, changed, people, fresh, reacted, snoozed, found?.third == true)
    }

    private fun update(seen: Seen) {
        adopt(seen.fresh)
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
        val index = shown.indexOfFirst { it.message.id == changed.messageID && it.message.chat == changed.key }
        if (index < 0) return
        val now = changed.page.firstOrNull { it.id == changed.messageID }
        // An unsent message is gone from here, whether the network leaves a line for it or not.
        if (now != null && !now.unsent) {
            if (now.body == shown[index].message.body) return
            shown[index] = Line(now.copy(chat = changed.key))
        } else {
            // Older than the page is out of reach, which is not the same as gone.
            val first = changed.page.firstOrNull()
            if (first != null && shown[index].message.timestampMS < first.timestampMS) return
            shown.removeAt(index)
        }
        if (shown.isEmpty()) return drop(slot)
        // One that was swiped away stays away.
        if (chat != null && shown(slot) != null) render(slot, chat, quiet = true, seen)
    }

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
        if (slot is Slot.Person) { if (shown(slot) == null) replyTo.remove(slot); replyTo.putIfAbsent(slot, replyChat(seen.people[slot], chat.key)) }
        val who = event.name.ifEmpty { chat.name.ifEmpty { context.getString(R.string.notify_someone) } }
        val text = reactionText(who, event.emoji, reacted.message)
        val line = Line(
            Message("reaction|${event.messageID}|${event.emoji}|$who", who, text, "", System.currentTimeMillis(), false, chat = chat.key),
            Reacting(event.messageID, event.emoji, who),
        )
        val fresh = shown(slot) == null && lines[slot].isNullOrEmpty()
        val shownLines = lines.getOrPut(slot) { mutableListOf() }
        shownLines.removeAll { it.reaction == line.reaction && it.message.chat == chat.key }
        shownLines.add(line)
        shownLines.sortBy { it.message.timestampMS }
        while (shownLines.size > MAX_LINES) shownLines.removeAt(0)
        names[slot] = seen.people[slot]?.name ?: chat.name
        if (fresh && !chat.unread) reactionOnly.add(slot)
        // New in the reactions channel, which is silent; an update of a posted one only alerts once.
        render(slot, chat, quiet = true, seen, channel = if (shown(slot) == null) REACTIONS else CHANNEL, reaction = true)
    }

    /** The words of a reaction line: who reacted, with what, and to what the message says now. */
    private fun reactionText(who: String, emoji: String, message: Message?): String {
        val original = message?.takeIf { !it.unsent }
        val about = original?.body?.ifEmpty { original.media?.name }?.takeIf { it.isNotEmpty() } ?: context.getString(R.string.notify_a_message)
        return context.getString(R.string.notify_reacted_to, who, emoji, about.take(REACTION_QUOTE))
    }

    /**
     * A reaction that was taken back, or whose message is gone, is no longer said, and one whose message was edited
     * says what it says now: the old words are not kept.
     */
    private fun reviseReactions(changed: Changed, chat: Chat?, seen: Seen) {
        val slot = seen.slot(changed.key)
        val shown = lines[slot] ?: return
        val ours = shown.filter { it.reaction?.messageID == changed.messageID && it.message.chat == changed.key }
        if (ours.isEmpty()) return
        val now = changed.page.firstOrNull { it.id == changed.messageID }
        // A message older than a full page is out of reach, which is not the same as gone.
        if (now == null && changed.page.size >= PAGE) return
        var edited = false
        for (line in ours) {
            val (_, emoji, who) = line.reaction!!
            val kept = now != null && !now.unsent && (!changed.reaction || now.reactions.any { it.emoji == emoji && it.count > 0 })
            val index = shown.indexOf(line)
            if (!kept) {
                shown.removeAt(index)
                edited = true
            } else {
                val text = reactionText(who, emoji, now)
                if (text != line.message.body) {
                    shown[index] = Line(line.message.copy(body = text), line.reaction)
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
            val open = (key as? Slot.Chat)?.key.let { it != null && (it == Engine.onScreen || it in Engine.onScreenPerson) } ||
                seen.people[key]?.members?.any { it.key in Engine.onScreenPerson } == true
            open.also { if (it) cancel(key) }
        }
        val shown = active
            .filter { it.id == CHAT_NOTIFICATION }
            .mapNotNull { slotOfTag(it.tag) }
            .toSet() + lines.keys + waiting.keys
        val read = shown.filter { key ->
            if (key in reactionOnly) return@filter false
            when (key) {
                is Slot.Person -> {
                    if (!seen.peopleKnown) return@filter false
                    // Read when none of the person's chats is unread, or the person has no more than one chat now.
                    seen.people[key]?.let { row -> row.members.none { it.unread && !it.archived } } != false
                }
                is Slot.Chat -> chats[key.key.network]?.let { it[key.key]?.unread != true } == true
            }
        }
        read.forEach(::cancel)
        if (read.isNotEmpty() && read.size == shown.size) take(null, SUMMARY)
    }

    /**
     * Where a person's notification replies to news from [chat]. Not to SMS while another chat of theirs takes a
     * reply: the owner has not chosen it, it is not encrypted and may cost.
     */
    private fun replyChat(row: PersonRow?, chat: ChatKey): ChatKey {
        if (chat.network != NetworkKind.SMS.id) return chat
        return row?.members.orEmpty().filter { it.key.network != NetworkKind.SMS.id && !it.archived && !it.request }
            .maxByOrNull { it.lastIncomingMS }?.key ?: chat
    }

    private fun post(chat: Chat, message: Message, seen: Seen) {
        val slot = seen.slot(chat.key)
        val row = seen.people[slot]
        names[slot] = row?.name ?: chat.name
        // Fixed by the first message of a notification, until it goes.
        if (row != null && shown(slot) == null) replyTo.remove(slot)
        if (row != null) replyTo.putIfAbsent(slot, replyChat(row, chat.key))
        val shown = lines.getOrPut(slot) { mutableListOf() }
        // A new message makes the chat unread, and it is read as any other.
        reactionOnly.remove(slot)
        shown.removeAll { it.message.id == message.id && it.message.chat == chat.key }
        shown.add(Line(message.copy(chat = chat.key)))
        shown.sortBy { it.message.timestampMS }
        while (shown.size > MAX_LINES) shown.removeAt(0)
        render(slot, chat, quiet = false, seen, reaction = false)
    }

    /** [reaction] says whether the news is a reaction; a mere change of the lines leaves that as it was. */
    private fun render(
        slot: Slot, chat: Chat, quiet: Boolean, seen: Seen, channel: String = CHANNEL,
        reaction: Boolean = shown(slot)?.extras?.getBoolean(REACTION) == true,
    ) {
        val row = seen.people[slot]
        val name = row?.name ?: chat.name
        val style = Notification.MessagingStyle(person(context.getString(R.string.notify_you)))
        if (chat.isGroup) {
            style.isGroupConversation = true
            style.conversationTitle = chat.name
        }
        for (shownLine in lines.getValue(slot)) {
            val line = shownLine.message
            val sender = if (line.fromMe) null else person(line.senderName.ifEmpty { name.ifEmpty { "?" } })
            style.addMessage(lineText(line), line.timestampMS, sender)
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
                    setSubText(lines.getValue(slot).mapNotNull { it.message.chat?.network }.distinct().joinToString(", ") { labels[it] ?: networkLabel(it) })
                } else if (chat.key.network != Accounts.HOME || Accounts.label(Accounts.HOME) != NetworkKind.MESSENGER.label) {
                    labels[chat.key.network]?.let { setSubText(it) }
                }
            }
            .build()
        val networks = lines.getValue(slot).mapNotNull { it.message.chat?.network }.distinct().ifEmpty { listOf(chat.key.network) }
        notification.extras.putCharSequence(NETWORKS, networks.joinToString(", ", transform = ::quietLabel))
        notification.extras.putBoolean(REACTION, reaction)
        publish(slot, notification)
    }

    private fun person(name: String) = Person.Builder().setName(name).build()

    // In both intents the URI keeps one chat's from being taken for another's.
    private fun open(key: Slot, name: String, row: PersonRow? = null) = PendingIntent.getActivity(
        context,
        0,
        (if (row != null) ThreadActivity.personIntent(context, row) else ThreadActivity.intent(context, addressOf(key), name))
            .setData(slotUri(key)),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** [target] is where a person's reply goes, and [label] its network, which the action names. */
    private fun replyAction(key: Slot, target: ChatKey? = null, label: String? = null): Notification.Action {
        val data = slotUri(key).buildUpon().apply {
            if (target != null) appendQueryParameter("n", target.network).appendQueryParameter("c", target.id)
        }.build()
        val send = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReplyReceiver::class.java).setData(data),
            // Mutable so that the typed text can be added; explicit, so it goes nowhere else.
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = if (label != null) context.getString(R.string.thread_reply_on, label) else context.getString(R.string.thread_reply)
        return Notification.Action.Builder(Icon.createWithResource(context, android.R.drawable.ic_menu_send), title, send)
            .addRemoteInput(RemoteInput.Builder(REPLY).setLabel(title).build())
            // Typing into a notification on a locked phone would be a way in: it asks for the unlock first.
            .apply { if (android.os.Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }
            .build()
    }

    /** [channel] is the base channel; the owner's lock-screen choice picks which of its two is posted to. */
    private fun builder(channel: String = CHANNEL, publicTitle: String = context.getString(R.string.notify_new_message)): Notification.Builder {
        val id = LockScreen.channel(context, manager, if (channel == REACTIONS) REACTIONS_SPEC else MESSAGES_SPEC)
        return LockScreen.protect(context, Notification.Builder(context, id), id, publicTitle)
            .setSmallIcon(R.drawable.ic_stat_pigeon)
            .setGroup(GROUP)
    }

    companion object {
        const val REACTION_QUOTE = 60
        private const val MAX_PATCHES = 200

        /** How many times the system was asked what is shown from the main thread: it should stay 0. Tests read it. */
        @Volatile internal var mainThreadReads = 0

        /** The engine's page: a message that is not in a full newest page may only be older. */
        const val PAGE = 50
        const val CHAT_NOTIFICATION = 2
        const val SUMMARY = 3
        const val STATE_NOTIFICATION = 4
        const val CALL_NOTIFICATION = 5
        const val SMS_NOT_SAVED = 7
        const val SMS_NOT_SENT = 8
        const val REPLY = "reply"

        /** What was typed into this chat's notification and did not go out; asked for once. */
        fun unsentText(context: Context, key: Slot): CharSequence? = UnsentReplies(context).take(key)
    }
}
