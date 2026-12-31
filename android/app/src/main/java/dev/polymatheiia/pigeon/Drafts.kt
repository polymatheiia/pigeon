package dev.polymatheiia.pigeon

/**
 * What was typed and could not be sent. A send waits on the network, so its answer can arrive after the screen it was
 * typed in is gone (a rotation, a font size change): the text is then handed to the screen that took its place, or kept
 * for the next one. Main thread only.
 */
object Drafts {
    /** [target] is the chat it was to go to, so that it does not come back under another network's chip. */
    class Draft(val text: String, val replyTo: Message?, val editing: Message?, val error: Throwable?, val target: ChatKey? = null)

    interface Screen {
        fun giveBack(draft: Draft)
    }

    private val live = mutableMapOf<Slot, Screen>()
    private val kept = mutableMapOf<Slot, Draft>()

    /** The screen showing [slot] now: it is given whatever came back while no screen was. */
    fun attach(slot: Slot, screen: Screen) {
        live[slot] = screen
        kept.remove(slot)?.let(screen::giveBack)
    }

    fun detach(slot: Slot, screen: Screen) {
        if (live[slot] === screen) live.remove(slot)
    }

    /** A send failed: to the screen that shows the chat now, which may not be the one it was typed in. */
    fun failed(slot: Slot, draft: Draft) {
        val screen = live[slot]
        if (screen != null) screen.giveBack(draft) else kept[slot] = draft
    }

    /**
     * Words from outside, such as a link: kept for the screen about to open, not put into one already open, where
     * they would join what is typed there. They never take the place of words the owner is still owed.
     */
    fun offer(slot: Slot, draft: Draft) {
        kept.getOrPut(slot) { draft }
    }

    /** The network was logged out of: what was typed for its chats goes too. */
    fun forget(network: String) {
        kept.keys.removeAll { it is Slot.Chat && it.key.network == network }
    }

    fun reset() {
        live.clear()
        kept.clear()
    }
}
