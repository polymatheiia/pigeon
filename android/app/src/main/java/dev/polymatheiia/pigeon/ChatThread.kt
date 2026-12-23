package dev.polymatheiia.pigeon

/**
 * A thread: the messages of one chat, or of all the chats of a person, in one order, each chat still stored on its own
 * network. Message IDs mean something only inside their chat, so every chat is paged from its own cursor.
 *
 * Every call blocks and is made off the main thread. It is named for the chats and not for the Kotlin `Thread`, which
 * it would hide in this package.
 *
 * [stamped] says whether each message is marked with the chat it came from, which a thread of several chats needs
 * and the thread of one chat does not show.
 */
class ChatThread(chats: List<ChatKey>, private val stamped: Boolean = true) {
    /** [behind] are the chats that have to load older messages before the thread can go further back. */
    class Page(val messages: List<Message>, val behind: List<ChatKey>)

    /**
     * What [loadOlder] found. [atStartOfAll]: nothing older is stored, and no network has more. [asked]: a network was
     * asked in a thread of several chats, so that what it gave may belong inside what is already shown and the whole
     * shown range is to be merged again.
     */
    class Older(val messages: List<Message>, val atStartOfAll: Boolean, val asked: Boolean)

    /** The chats of the thread; they change when a person gains or loses one. */
    @Volatile var chats: List<ChatKey> = chats

    /** The chats whose networks have no older messages; filled as they say so. */
    internal val atStart = java.util.concurrent.ConcurrentHashMap.newKeySet<ChatKey>()

    private val order = compareBy<Message>({ it.timestampMS }, { it.id })

    /** The newest page. */
    fun newest(inbox: Inbox): Page = before(inbox, emptyList())

    /**
     * A page of the thread before what is [shown] (nothing: the newest), oldest first. Each chat pages from its own
     * oldest shown message. It reaches back only as far as the chats that have more stored reach back, so that a page
     * is never cut inside a chat: what is older in that chat is the next page's. A chat with nothing older
     * stored that its network may still have more of holds the thread there instead, and is named in
     * [Page.behind]: nothing passes it before its network has been asked, because what it loads then would
     * belong inside what is already shown. [atStart] says which chats the network has no more of.
     */
    fun before(inbox: Inbox, shown: List<Message>): Page {
        val chats = chats
        val beforeMS = shown.minOfOrNull { it.timestampMS } ?: 0
        val only = chats.singleOrNull()
        val pages = chats.associateWith { chat ->
            val cursor = shown.filter { (it.chat ?: only) == chat }.minWithOrNull(order)
            val page = if (cursor != null) {
                inbox.source(chat.network).messages(chat.id, cursor.timestampMS, cursor.id)
            } else if (beforeMS > 0) {
                // A chat with nothing shown yet has no ID to page from, and an ID of another chat is not one of its own:
                // it is read up to and including the millisecond the thread starts at, and what is not before the oldest
                // shown message in the thread's order is dropped, so that none stamped alike with it is skipped.
                val first = shown.minWith(order)
                inbox.source(chat.network).messages(chat.id, beforeMS + 1, "").filter { order.compare(it, first) < 0 }
            } else {
                inbox.source(chat.network).messages(chat.id, 0, "")
            }
            if (stamped) page.map { it.copy(chat = chat) } else page
        }
        val behind = if (beforeMS > 0) chats.filter { pages.getValue(it).isEmpty() && !exhausted(inbox, it) } else emptyList()
        if (behind.isNotEmpty()) return Page(emptyList(), behind)
        // One chat has nothing to be cut inside of.
        val floor = if (chats.size < 2) null else pages.mapNotNull { (chat, page) ->
            val oldest = page.minWithOrNull(order) ?: return@mapNotNull null
            // Only a chat that has more stored than this page ends it there.
            oldest.takeIf { inbox.source(chat.network).messages(chat.id, oldest.timestampMS, oldest.id).isNotEmpty() }
        }.maxWithOrNull(order)
        val merged = pages.values.flatten().sortedWith(order).filter { floor == null || order.compare(it, floor) >= 0 }
        return Page(merged, emptyList())
    }

    /**
     * Older messages: stored ones first. When the thread is held at a chat that has nothing older stored, only that
     * chat asks its network, and then the page is read again: no chat is passed over while it still has more to load.
     * The networks that hold the thread are asked one after the other.
     */
    fun loadOlder(inbox: Inbox, shown: List<Message>): Older {
        var page = before(inbox, shown)
        var asked = false
        if (page.messages.isEmpty()) {
            // With nothing shown no chat holds the thread yet, and every chat that may have more is asked.
            val holding = page.behind.ifEmpty { if (shown.isEmpty()) chats.filter { !exhausted(inbox, it) } else emptyList() }
            for (chat in holding) {
                asked = true
                if (inbox.source(chat.network).loadOlder(chat.id)) atStart.add(chat)
            }
            page = before(inbox, shown)
        }
        return Older(page.messages, !mayHaveOlder(inbox, page.messages + shown), asked && chats.size > 1)
    }

    /**
     * Whether there may be messages older than [shown]: a network that has not said it has no more, or some that are
     * stored. No network is asked.
     */
    fun mayHaveOlder(inbox: Inbox, shown: List<Message>): Boolean =
        chats.any { !exhausted(inbox, it) } || before(inbox, shown).messages.isNotEmpty()

    /**
     * Whether the network of [chat] has nothing older to load. What the network knows is asked anew each time and not
     * kept in [atStart]: a chat without messages has nothing to load only until one comes.
     */
    private fun exhausted(inbox: Inbox, chat: ChatKey) =
        chat in atStart || runCatching { inbox.source(chat.network).nothingOlder(chat.id) }.getOrDefault(false)

    /** The chats of the thread that [known] does not say are read: a chat it does not list counts as unread. */
    fun unread(known: List<Chat>): List<ChatKey> = chats.filter { chat -> known.firstOrNull { it.key == chat }?.unread != false }

    /** The newest message that came in on [chat], null when there is none or the network cannot say. */
    fun newestIncoming(inbox: Inbox, chat: ChatKey): String? =
        runCatching { inbox.source(chat.network).messages(chat.id, 0).lastOrNull { !it.fromMe && it.notice == "" }?.id }.getOrNull()

    /**
     * Marks the [unread] chats read, each on its own network. A chat named in [ifNothingNewSince] is left unread when
     * something came into it since the ID given there was its newest incoming message: it was not seen. Every chat is
     * tried, and the first failure is thrown after the last.
     */
    fun markRead(inbox: Inbox, unread: Collection<ChatKey> = chats, ifNothingNewSince: Map<ChatKey, String?> = emptyMap()) {
        var failure: Throwable? = null
        for (chat in unread) {
            if (chat in ifNothingNewSince && newestIncoming(inbox, chat) != ifNothingNewSince[chat]) continue
            runCatching { inbox.source(chat.network).markRead(chat.id) }.onFailure { failure = failure ?: it }
        }
        failure?.let { throw it }
    }

    /**
     * Pages back from [newest] until the thread reaches [timeMS]: for a message a search found, and for a screen that
     * shows more than the newest page. The loop is capped, because a time that is never reached must not page forever.
     */
    fun through(inbox: Inbox, newest: List<Message>, timeMS: Long): List<Message> {
        var all = newest
        var pages = 0
        while (all.isNotEmpty() && all.first().timestampMS > timeMS && pages++ < MAX_PAGES) {
            val page = before(inbox, all).messages
            if (page.isEmpty()) break
            all = page + all
        }
        return all
    }

    private companion object {
        const val MAX_PAGES = 400
    }
}
