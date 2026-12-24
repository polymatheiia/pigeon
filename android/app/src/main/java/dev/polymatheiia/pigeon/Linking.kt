package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView

/** A chat as one line of a list that asks whether two are one person: its name, network and last message. */
internal fun describe(chat: Chat, labels: Map<String, String>) =
    "${chat.name.ifEmpty { UNNAMED }} (${labels[chat.key.network] ?: networkLabel(chat.key.network)})" +
        chat.preview.takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()

/** Asks, then links two chats as one person's. The messages stay where they are. */
internal fun confirmLink(context: Context, a: Chat, b: Chat, labels: Map<String, String>, done: (Result<Unit>) -> Unit) {
    AlertDialog.Builder(context)
        .setMessage("Same person?\n\n${describe(a, labels)}\n\n${describe(b, labels)}\n\nTheir messages stay where they are. You can undo this.")
        .setNegativeButton(context.getString(R.string.action_cancel), null)
        .setPositiveButton(context.getString(R.string.thread_link)) { _, _ ->
            Engine.call(context, { api -> api.linkChats(a.key.network, a.key.id, b.key.network, b.key.id) }, done)
        }
        .showThemed()
}

/** The suggestions: both chats with their pictures and last messages, to link or to turn down for good. */
class SuggestionsActivity : Screen<Pair<List<Suggestion>, Map<String, String>>>() {
    private lateinit var adapter: SuggestionAdapter

    override fun onDestroy() {
        Pictures.unlisten(this)
        super.onDestroy()
    }

    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        content(R.layout.suggestions)
        adapter = SuggestionAdapter(this, ::link, ::dismiss)
        findViewById<ListView>(R.id.list).adapter = adapter
        Pictures.listen(this) { adapter.notifyDataSetChanged() }
    }

    override fun load(inbox: Inbox, halted: String): Pair<List<Suggestion>, Map<String, String>> {
        return inbox.suggestions() to inbox.sources.associate { it.network to it.label }
    }

    override fun show(data: Pair<List<Suggestion>, Map<String, String>>) {
        adapter.labels = data.second
        adapter.clear()
        adapter.addAll(data.first)
        findViewById<View>(R.id.empty).visibility = if (data.first.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun link(suggestion: Suggestion) {
        confirmLink(this, suggestion.a, suggestion.b, adapter.labels) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }

    private fun dismiss(suggestion: Suggestion) {
        showError(null)
        Engine.call(this, { api ->
            api.dismissSuggestion(suggestion.a.key.network, suggestion.a.key.id, suggestion.b.key.network, suggestion.b.key.id)
        }) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }
}

private class SuggestionAdapter(
    context: Context,
    private val onLink: (Suggestion) -> Unit,
    private val onDismiss: (Suggestion) -> Unit,
) : ArrayAdapter<Suggestion>(context, R.layout.suggestion_row) {
    var labels = emptyMap<String, String>()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: View.inflate(context, R.layout.suggestion_row, null)
        val suggestion = getItem(position)!!
        view.findViewById<TextView>(R.id.reason).text =
            if (suggestion.reason == "phone") "Same phone number" else "Same name"
        view.findViewById<TextView>(R.id.side_a).text = describe(suggestion.a, labels)
        view.findViewById<TextView>(R.id.side_b).text = describe(suggestion.b, labels)
        val palette = Look.of(context).palette
        for ((id, chat) in listOf(R.id.picture_a to suggestion.a, R.id.picture_b to suggestion.b)) {
            val picture = view.findViewById<ImageView>(id)
            picture.clipToCircle()
            Pictures.show(context, picture, chat.key, InitialDrawable(initialOf(chat.name), palette))
        }
        view.findViewById<Button>(R.id.link).setOnClickListener { onLink(suggestion) }
        view.findViewById<Button>(R.id.dismiss).setOnClickListener { onDismiss(suggestion) }
        return view
    }
}

/** Picks the person that a chat is the same as. */
class LinkActivity : Screen<Pair<List<PersonRow>, Map<String, String>>>() {
    private lateinit var from: ChatKey
    private var fromChat: Chat? = null
    private lateinit var adapter: ArrayAdapter<PersonRow>
    private var labels = emptyMap<String, String>()

    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        content(R.layout.link)
        from = ChatKey(intent.getStringExtra(NETWORK)!!, intent.getStringExtra(CHAT_ID)!!)
        findViewById<TextView>(R.id.link_title).text = "Link ${intent.getStringExtra(NAME).orEmpty().ifEmpty { UNNAMED }} to"
        adapter = object : ArrayAdapter<PersonRow>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val row = getItem(position)!!
                val p = Look.of(context).palette
                view.minimumHeight = resources.getDimensionPixelSize(R.dimen.row_min_height)
                view.setPaddingRelative(resources.getDimensionPixelSize(R.dimen.space_l), resources.getDimensionPixelSize(R.dimen.space_s), resources.getDimensionPixelSize(R.dimen.space_l), resources.getDimensionPixelSize(R.dimen.space_s))
                view.findViewById<TextView>(android.R.id.text1).apply {
                    setTextAppearance(R.style.TextAppearance_App_Body)
                    setTextColor(p.onSurface)
                    text = row.name.ifEmpty { UNNAMED }
                }
                view.findViewById<TextView>(android.R.id.text2).apply {
                    setTextAppearance(R.style.TextAppearance_App_Secondary)
                    setTextColor(p.muted)
                }
                view.findViewById<TextView>(android.R.id.text2).text =
                    row.shown.map { labels[it.key.network] ?: networkLabel(it.key.network) }.distinct().joinToString(", ")
                return view
            }
        }
        findViewById<ListView>(R.id.list).apply {
            adapter = this@LinkActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                val row = this@LinkActivity.adapter.getItem(position)!!
                val mine = fromChat ?: return@setOnItemClickListener
                confirmLink(context, mine, row.primary, labels) { result ->
                    result.fold({ finish() }, ::showError)
                }
            }
        }
    }

    /** One-to-one chats of people, other than the chat's own person. */
    override fun load(inbox: Inbox, halted: String): Pair<List<PersonRow>, Map<String, String>> {
        val rows = inbox.rows().first
        val own = rows.firstOrNull { row -> row.members.any { it.key == from } }
        fromChat = own?.members?.firstOrNull { it.key == from }
        val others = rows.filter { it !== own && it.personID != 0L && !it.request && it.members.none { m -> m.isGroup } }
        return others to inbox.sources.associate { it.network to it.label }
    }

    override fun show(data: Pair<List<PersonRow>, Map<String, String>>) {
        labels = data.second
        adapter.clear()
        adapter.addAll(data.first)
    }

    companion object {
        private const val NETWORK = "network"
        private const val CHAT_ID = "chatID"
        private const val NAME = "name"

        fun intent(context: Context, key: ChatKey, name: String) = Intent(context, LinkActivity::class.java)
            .putExtra(NETWORK, key.network).putExtra(CHAT_ID, key.id).putExtra(NAME, name)
    }
}
