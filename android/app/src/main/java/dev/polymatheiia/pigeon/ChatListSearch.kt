package dev.polymatheiia.pigeon

import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView

/**
 * The search of the chat list: a pause after the last key, one question at a time (an answer that comes after a newer
 * question is dropped), the results in their own list over the chats, and a line that says what was not searched.
 */
internal class ChatListSearch(private val screen: ThemedActivity, private val showError: (Throwable?) -> Unit) {
    private var seq = 0
    private val handler = Handler(Looper.getMainLooper())
    private val results = HitAdapter(screen)

    /** What each network is called. */
    var labels = emptyMap<String, String>()

    fun bind() {
        screen.findViewById<ListView>(R.id.search_results).apply {
            adapter = results
            setOnItemClickListener { _, _, position, _ ->
                val hit = results.getItem(position)!!
                screen.startActivity(ThreadActivity.intent(context, hit.key, hit.chatName, hit.messageID, hit.timestampMS))
            }
        }
        screen.findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = search(s.toString())
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
    }

    fun paint(look: ListLook) {
        results.look = look
        results.notifyDataSetChanged()
    }

    private fun search(query: String) {
        val mine = ++seq
        handler.removeCallbacksAndMessages(null)
        val typed = query.trim()
        show(typed.isNotEmpty())
        if (typed.isEmpty()) return
        handler.postDelayed({
            // Not on the reading thread: a network that is slow to search must not hold up the screens and the notifier.
            Engine.call(screen, { api -> Engine.inbox(api).search(typed) }) { result ->
                if (mine != seq || screen.isDestroyed) return@call
                result.fold({ (hits, failures) ->
                    results.labels = labels
                    results.setNotifyOnChange(false)
                    results.clear()
                    results.addAll(hits)
                    results.notifyDataSetChanged()
                    screen.findViewById<TextView>(R.id.search_note).apply {
                        text = when {
                            failures.isNotEmpty() -> "Not searched: ${failures.joinToString("; ")}"
                            hits.isEmpty() -> "Nothing found"
                            else -> ""
                        }
                        visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                    }
                }, { showError(it) })
            }
        }, PAUSE_MS)
    }

    private fun show(on: Boolean) {
        screen.findViewById<View>(R.id.search_results).visibility = if (on) View.VISIBLE else View.GONE
        // A list that is empty while it is searched is not what the owner is looking at.
        screen.findViewById<ListView>(R.id.chats).apply {
            // The order matters: taking the empty view away shows the list, and giving it back hides an empty one.
            if (on) {
                emptyView = null
                visibility = View.GONE
            } else {
                visibility = View.VISIBLE
                emptyView = screen.findViewById(R.id.empty)
            }
        }
        if (on) screen.findViewById<View>(R.id.empty).visibility = View.GONE
        if (!on) screen.findViewById<TextView>(R.id.search_note).apply {
            text = ""
            visibility = View.GONE
        }
    }

    private companion object {
        const val PAUSE_MS = 250L
    }
}
