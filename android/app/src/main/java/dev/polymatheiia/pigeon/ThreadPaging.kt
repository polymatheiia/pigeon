package dev.polymatheiia.pigeon

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.AbsListView
import android.widget.ListView
import android.widget.TextView

/**
 * How a thread's list is scrolled and paged: older messages on a pull at the top or on the button, what is on screen
 * told to the media rows, and the list kept still when a page is put in front. The messages themselves stay the
 * screen's: this asks for them through [display].
 */
internal class ThreadPaging(
    private val screen: ThemedActivity,
    private val list: ListView,
    private val thread: ChatThread,
    private val media: MediaRows,
    private val shown: () -> List<Message>,
    private val display: (List<Message>) -> Unit,
    private val halted: () -> String,
    /** Which message of which account a shown one is. */
    private val refOf: (Message) -> MessageRef,
    private val showError: (Throwable?) -> Unit,
    /** Reload, with the whole shown range merged again. */
    private val reloadAll: () -> Unit,
) {
    private var loadingOlder = false

    /** Whether there may be older messages: as of the last load, or the last time older ones were asked for. */
    private var mayHaveOlder = true
    private var syncPosted = false
    private val touchedFiles = HashSet<MessageRef>()

    fun bind() {
        screen.findViewById<View>(R.id.load_older).setOnClickListener { loadOlder() }
        loadOlderOnPullAtTop()
        syncMediaWithScreen()
    }

    /** The button for older messages: there while there may be some, and not while they are loaded or the network is stopped. */
    fun updateOlder(mayHaveOlder: Boolean = this.mayHaveOlder) {
        this.mayHaveOlder = mayHaveOlder
        screen.findViewById<View>(R.id.load_older).visibility = if (mayHaveOlder && !loadingOlder && halted() == "") View.VISIBLE else View.GONE
    }

    fun scrollTo(message: Pair<ChatKey?, String>) {
        val index = shown().indexOfFirst { it.inThread == message }
        if (index >= 0) Motion.scrollTo(list, index)
    }

    /** What is on screen, once the list has settled: only that is asked for, and what scrolled away is let go. */
    private fun syncMediaWithScreen() {
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, state: Int) {}

            override fun onScroll(view: AbsListView, first: Int, count: Int, total: Int) {
                // Not while the list is laying out: the rows change their own size.
                if (syncPosted) return
                syncPosted = true
                view.post {
                    syncPosted = false
                    syncVisibleMedia()
                }
            }
        })
    }

    fun syncVisibleMedia() {
        val all = shown()
        val from = list.firstVisiblePosition.coerceIn(0, all.size)
        val visible = all.subList(from, (from + list.childCount).coerceAtMost(all.size))
        media.sync(visible)
        touchSeenFiles(visible)
    }

    /** Files on screen count as used, so the cache evicts what nobody looks at first. Once per message per screen. */
    private fun touchSeenFiles(visible: List<Message>) {
        val seen = visible.filter { it.media != null && media.path(it).isNotEmpty() && touchedFiles.add(refOf(it)) }.map(refOf)
        if (seen.isEmpty()) return
        // Best effort: a failed touch only means a file may be evicted a little early.
        Engine.call(screen, { api ->
            val inbox = Engine.inbox(api)
            seen.groupBy { it.network }.forEach { (network, files) -> inbox.source(network).touch(files.map { it.id }) }
        }) { }
    }

    /** Only a pull by the owner loads more: never the layout or a new message. */
    private fun loadOlderOnPullAtTop() {
        val slop = ViewConfiguration.get(screen).scaledTouchSlop
        var downY = 0f
        list.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = event.y
                MotionEvent.ACTION_UP -> if (event.y - downY > slop && !view.canScrollVertically(-1)) loadOlder()
            }
            false
        }
    }

    /** Stored messages come first; the network is asked only past them. */
    private fun loadOlder() {
        if (loadingOlder || !mayHaveOlder || halted() != "") return
        loadingOlder = true
        updateOlder()
        showError(null)
        showHistoryState(screen.getString(R.string.thread_loading_older_messages))
        val snapshot = shown().toList()
        Engine.call(screen, { api -> thread.loadOlder(Engine.inbox(api), snapshot) }) { result ->
            loadingOlder = false
            result.fold({ older ->
                prepend(older.messages)
                showHistoryState(if (older.atStartOfAll) screen.getString(R.string.thread_beginning_of_history) else null)
                updateOlder(!older.atStartOfAll)
                // The whole shown range is merged again, so that nothing a network just loaded is left out of it.
                if (older.asked) reloadAll()
            }, {
                showHistoryState(null)
                updateOlder()
                showError(it)
            })
        }
    }

    private fun prepend(page: List<Message>) {
        val known = shown().map { it.inThread }.toSet()
        val added = page.filter { it.inThread !in known }
        if (added.isEmpty()) return
        val position = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        display(added + shown())
        list.setSelectionFromTop(position + added.size, top)
    }

    private fun showHistoryState(state: String?) {
        screen.findViewById<TextView>(R.id.history_state).apply {
            text = state
            visibility = if (state == null) View.GONE else View.VISIBLE
        }
    }
}
