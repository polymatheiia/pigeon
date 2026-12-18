package dev.quemachine.unifiedmessenger

/** A person's thread: the messages of all their chats in one order, each chat still stored on its own network. */
internal object PersonThread {
    /** [behind] are the chats that have to load older messages before the thread can go further back. */
    class Page(val messages: List<Message>, val behind: List<ChatKey>)

    private val order = compareBy<Message>({ it.timestampMS }, { it.id })

    /**
     * A page of the merged thread before what is [shown] (nothing: the newest), oldest first. Each chat pages
     * from its own oldest shown message, because message IDs mean something only inside their chat. It reaches back only as far as the chats that have more stored reach back, so that a page
     * is never cut inside a chat: what is older in that chat is the next page's. A chat with nothing older
     * stored that its network may still have more of holds the thread there instead, and is named in
     * [Page.behind]: nothing passes it before its network has been asked, because what it loads then would
     * belong inside what is already shown. atStart says which chats the network has no more of.
     */
    fun page(inbox: Inbox, chats: List<ChatKey>, shown: List<Message>, atStart: Set<ChatKey>): Page {
        val beforeMS = shown.minOfOrNull { it.timestampMS } ?: 0
        val pages = chats.associateWith { chat ->
            val cursor = shown.filter { it.chat == chat }.minWithOrNull(order)
            if (cursor != null) {
                inbox.source(chat.network).messages(chat.id, cursor.timestampMS, cursor.id).map { it.copy(chat = chat) }
            } else if (beforeMS > 0) {
                // A chat with nothing shown yet has no ID to page from, and an ID of another chat is not one of its own:
                // it is read up to and including the millisecond the thread starts at, and what is not before the oldest
                // shown message in the thread's order is dropped, so that none stamped alike with it is skipped.
                val first = shown.minWith(order)
                inbox.source(chat.network).messages(chat.id, beforeMS + 1, "")
                    .filter { order.compare(it, first) < 0 }.map { it.copy(chat = chat) }
            } else {
                inbox.source(chat.network).messages(chat.id, 0, "").map { it.copy(chat = chat) }
            }
        }
        val behind = if (beforeMS > 0) chats.filter { pages.getValue(it).isEmpty() && it !in atStart } else emptyList()
        if (behind.isNotEmpty()) return Page(emptyList(), behind)
        val floor = pages.mapNotNull { (chat, page) ->
            val oldest = page.minWithOrNull(order) ?: return@mapNotNull null
            // Only a chat that has more stored than this page ends it there.
            oldest.takeIf { inbox.source(chat.network).messages(chat.id, oldest.timestampMS, oldest.id).isNotEmpty() }
        }.maxWithOrNull(order)
        val merged = pages.values.flatten().sortedWith(order).filter { floor == null || order.compare(it, floor) >= 0 }
        return Page(merged, emptyList())
    }

    /** Pages back until the thread reaches [oldestMS], for a screen that shows more than the newest page. */
    fun back(inbox: Inbox, chats: List<ChatKey>, newest: List<Message>, oldestMS: Long, atStart: Set<ChatKey>): List<Message> {
        var all = newest
        while (all.isNotEmpty() && all.first().timestampMS > oldestMS) {
            val page = page(inbox, chats, all, atStart).messages
            if (page.isEmpty()) break
            all = page + all
        }
        return all
    }
}
