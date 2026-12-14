package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

class ThreadActivity : Screen<List<Message>>() {
    private lateinit var key: ChatKey
    private lateinit var messages: MessageAdapter
    private lateinit var list: ListView

    private var shown = emptyList<Message>()
    private var loadingOlder = false
    private var atStart = false
    private var markedRead: String? = null
    private var resumed = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.thread)
        key = ChatKey(intent.getStringExtra(NETWORK)!!, intent.getStringExtra(CHAT_ID)!!)
        findViewById<TextView>(R.id.title).text = intent.getStringExtra(NAME)

        messages = MessageAdapter(this)
        list = findViewById(R.id.messages)
        list.adapter = messages
        loadOlderOnPullAtTop()

        val input = findViewById<EditText>(R.id.text)
        findViewById<Button>(R.id.send).setOnClickListener {
            val text = input.text.toString()
            if (text.isBlank()) return@setOnClickListener
            // Cleared at once, so that a second tap cannot send it again.
            input.text.clear()
            showError(null)
            Engine.call(this, { source(it).send(key.id, text) }) { result ->
                result.onFailure {
                    if (input.text.isEmpty()) input.setText(text)
                    showError(it)
                }
                refresh()
            }
        }
    }

    override fun onResume() {
        resumed = true
        super.onResume()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    private fun source(api: EngineApi) = Engine.inbox(api).source(key.network)

    override fun stopped(api: EngineApi) = source(api).let { it.state().stopped to it.label }

    override fun load(api: EngineApi, halted: String) = source(api).messages(key.id, 0)

    override fun show(data: List<Message>) {
        // Keep the older pages already loaded in front of the newest one.
        val newest = data.map { it.id }.toSet()
        val first = data.firstOrNull()?.timestampMS ?: Long.MIN_VALUE
        display(shown.filter { it.timestampMS <= first && it.id !in newest } + data)
        findViewById<View>(R.id.send_box).visibility = if (halted == "") View.VISIBLE else View.GONE
        markRead()
    }

    private fun display(all: List<Message>) {
        shown = all
        messages.setNotifyOnChange(false)
        messages.clear()
        messages.addAll(all)
        messages.notifyDataSetChanged()
    }

    private fun markRead() {
        if (!resumed || halted != "") return
        val incoming = shown.lastOrNull { !it.fromMe }?.id ?: return
        if (incoming == markedRead) return
        markedRead = incoming
        Engine.call(this, { source(it).markRead(key.id) }) { result ->
            result.onFailure {
                markedRead = null
                showError(it)
            }
        }
    }

    /** Only a pull by the owner loads more: never the layout or a new message. */
    private fun loadOlderOnPullAtTop() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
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
        if (loadingOlder || atStart || halted != "") return
        loadingOlder = true
        showError(null)
        showHistoryState("Loading older messages…")
        val oldest = shown.firstOrNull()?.timestampMS ?: 0
        Engine.call(this, { api ->
            val source = source(api)
            var page = if (oldest > 0) source.messages(key.id, oldest) else emptyList()
            var end = false
            if (page.isEmpty()) {
                end = source.loadOlder(key.id)
                page = source.messages(key.id, oldest)
            }
            page to end
        }) { result ->
            loadingOlder = false
            result.fold({ (page, end) ->
                atStart = end
                prepend(page)
                showHistoryState(if (end) "Beginning of history" else null)
            }, {
                showHistoryState(null)
                showError(it)
            })
        }
    }

    private fun prepend(page: List<Message>) {
        val known = shown.map { it.id }.toSet()
        val added = page.filter { it.id !in known }
        if (added.isEmpty()) return
        val position = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        display(added + shown)
        list.setSelectionFromTop(position + added.size, top)
    }

    private fun showHistoryState(state: String?) {
        findViewById<TextView>(R.id.history_state).apply {
            text = state
            visibility = if (state == null) View.GONE else View.VISIBLE
        }
    }

    companion object {
        private const val NETWORK = "network"
        private const val CHAT_ID = "chatID"
        private const val NAME = "name"

        fun intent(context: Context, key: ChatKey, name: String): Intent =
            Intent(context, ThreadActivity::class.java)
                .putExtra(NETWORK, key.network).putExtra(CHAT_ID, key.id).putExtra(NAME, name)
    }
}

private class MessageAdapter(context: Context) : ArrayAdapter<Message>(context, R.layout.message) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = (convertView ?: View.inflate(context, R.layout.message, null)) as LinearLayout
        val message = getItem(position)!!
        view.gravity = if (message.fromMe) Gravity.END else Gravity.START
        view.findViewById<TextView>(R.id.sender).apply {
            text = message.senderName
            visibility = if (message.fromMe) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.body).text = message.body
        view.findViewById<TextView>(R.id.status).apply {
            text = message.status
            visibility = if (message.status == "") View.GONE else View.VISIBLE
        }
        return view
    }
}
