package dev.polymatheiia.pigeon

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import java.util.UUID

private const val TOKEN = "new-chat"

/** What a chat or a person without a name is called on screen. */
internal const val UNNAMED = "(no name)"

private const val CHECKED = "✓ "

/**
 * What the owner is doing on the new-chat screen, from its start to its end. It is kept for the whole
 * process, apart from the screen: a screen that is recreated finds it again by its token and shows
 * where it is, and cannot start a request a second time. Only the main thread touches it.
 *
 * Every search, chat and group is a request on the owner's account, so each runs once for each
 * thing the owner does: a search only when it is submitted, and never while another is out.
 */
internal class NewChat private constructor(val token: String, network: String) {
    /** The account the searches and chats are made on. */
    var network = network
        private set

    /** The network is chosen, by the first load or by the owner: from here only the owner changes it. */
    @Volatile var settled = false
        private set

    fun settle(on: String) {
        if (settled) return
        settled = true
        // A search the owner was quick enough to start stays on the network it was made on.
        if (!searching && !making && searched == null) network = on
    }

    enum class Mode { PERSON, GROUP }

    /** What to open, once, when a chat has been made. */
    class Opened(val key: ChatKey, val name: String)

    /** A group that may exist keeps this screen on the group side, where it is told. */
    var mode = if (groupMaybeCreated != 0L) Mode.GROUP else Mode.PERSON

    /** The people the last search found, and the text it was for. */
    var results = emptyList<Person>()
        private set
    var searched: String? = null
        private set

    /** Who is picked for the group, in the order they were picked. */
    val picked = LinkedHashMap<String, Person>()

    var searching = false
        private set

    /** A chat or a group is being made. */
    var making = false
        private set

    /** The group may exist: asking again could make a second one. Only [makeAgain] lifts it. */
    val locked get() = groupMaybeCreated != 0L

    var error: String? = if (groupMaybeCreated != 0L) maybeCreatedNotice() else null
        private set

    var opened: Opened? = null

    /** The screen that shows it, if there is one. */
    var listener: (() -> Unit)? = null

    private fun changed() = listener?.invoke()

    /**
     * Moves to another account. What was found on the first is no use on the second, so it goes; nothing is
     * asked of the network. Refused while something is out, as any second thing is.
     */
    fun useNetwork(next: String): Boolean {
        if (next == network) return true
        if (searching || making) {
            refuse("Something is still going on. Try again in a moment.")
            return false
        }
        network = next
        results = emptyList()
        searched = null
        picked.clear()
        error = null
        changed()
        return true
    }

    /** Says why nothing was done. */
    fun refuse(message: String) {
        error = message
        changed()
    }

    /** True if it asked the engine. False if it was blank, a repeat of what is shown, or something is already out. */
    fun search(app: android.content.Context, text: String): Boolean {
        val query = text.trim()
        if (query.isEmpty() || searching || query == searched) return false
        searching = true
        error = null
        Engine.call(app, { api -> Engine.inbox(api).source(network).search(query) }) { result ->
            searching = false
            result.fold({
                results = it
                searched = query
            }, { error = it.message ?: it.toString() })
            changed()
        }
        changed()
        return true
    }

    /** One person: makes the chat, once however often it is asked for. */
    fun start(app: android.content.Context, person: Person): Boolean {
        if (making || active != null) return busy()
        making = true
        active = this
        error = null
        Engine.call(app, { api -> Engine.inbox(api).source(network).startChat(person.id) }) { result ->
            making = false
            active = null
            result.fold({ opened = Opened(ChatKey(network, it), person.name) }, { error = it.message ?: it.toString() })
            changed()
        }
        changed()
        return true
    }

    fun toggle(person: Person) {
        if (making || locked) return
        if (picked.remove(person.id) == null) picked[person.id] = person
        changed()
    }

    fun canCreate(name: String) = !making && !locked && name.isNotBlank() && picked.size >= 2

    /** A group: makes it, once however often it is asked for. */
    fun create(app: android.content.Context, name: String): Boolean {
        if (!canCreate(name)) return false
        if (active != null) return busy()
        val called = name.trim()
        val ids = picked.keys.toList()
        making = true
        active = this
        error = null
        Engine.call(app, { api -> Engine.inbox(api).source(network).createGroup(called, ids) }) { result ->
            making = false
            active = null
            result.fold({ opened = Opened(ChatKey(network, it), called) }, { cause ->
                if (cause.groupMaybeCreated()) {
                    // For the process, not for this screen: the owner may have left it by now.
                    groupMaybeCreated = System.currentTimeMillis()
                    groupMaybeCreatedBy = networkLabel(network)
                    error = maybeCreatedNotice()
                } else {
                    error = cause.message ?: cause.toString()
                }
            })
            changed()
        }
        changed()
        return true
    }

    /** The owner has looked at the chat list and wants the group made again: the one action that lifts the lock. */
    fun makeAgain() {
        groupMaybeCreated = 0L
        error = null
        changed()
    }

    private fun busy(): Boolean {
        // Something else is being made, here or on a screen that was left: that must finish first.
        if (!making) refuse("Something is still being made. Try again in a moment.")
        return false
    }

    fun discard() {
        listener = null
        all.remove(token)
    }

    companion object {
        private val all = mutableMapOf<String, NewChat>()

        /** The one that has a chat or a group out, in the whole process. */
        private var active: NewChat? = null

        /**
         * When a group request ended without telling whether the group exists, or 0. It is kept for the
         * process, whatever screen is open, and ends only with the process or [makeAgain].
         */
        var groupMaybeCreated = 0L
            private set

        /** Whose group may exist, for the words of the notice. */
        private var groupMaybeCreatedBy = "Messenger"

        const val MAYBE_CREATED_NOTICE = "Messenger may already have created this group. " +
            "Check your chat list before trying again. To make it again, use \"Make it again\" after checking."

        fun maybeCreatedNotice() = MAYBE_CREATED_NOTICE.replaceFirst("Messenger", groupMaybeCreatedBy)

        fun find(token: String) = all[token]

        fun start(network: String): NewChat = NewChat(UUID.randomUUID().toString(), network).also { all[it.token] = it }

        /** For tests. */
        fun reset() {
            all.clear()
            active = null
            groupMaybeCreated = 0L
            groupMaybeCreatedBy = "Messenger"
        }
    }
}

/**
 * [network] is the one the load was for. [accounts] is each network a chat can be started on now, and [network], as
 * network to name; empty when the app has only one network.
 */
class NewChatState(val network: String, val notice: String, val accounts: List<Pair<String, String>> = emptyList())

/** The network the owner searched on last, where the next new chat starts. Kept on this phone, not in a backup. */
internal class LastNetwork(context: android.content.Context) {
    private val prefs = context.applicationContext.getSharedPreferences("new-chat", android.content.Context.MODE_PRIVATE)

    var network: String?
        get() = prefs.getString("network", null)
        set(value) = prefs.edit().putString("network", value).apply()
}

private const val NETWORK = "network"

/** Finds people by a search the owner submits, and starts a chat with one or a group with several. */
class NewChatActivity : Screen<NewChatState>() {
    companion object {
        /** Opens with an account already chosen. */
        fun intent(context: android.content.Context, network: String) =
            android.content.Intent(context, NewChatActivity::class.java).putExtra(NETWORK, network)
    }

    private var chat: NewChat? = null
    private var accounts = emptyList<Pair<String, String>>()
    private var settingAccount = false

    override val network get() = chat?.network ?: intent.getStringExtra(NETWORK) ?: LastNetwork(this).network ?: Accounts.HOME

    /** Until the choice is settled: the network asked for or used last if it can start a chat now, or else the first that can. */
    override fun networkIn(inbox: Inbox): String {
        val current = network
        if (chat?.settled == true) return current
        return inbox.sources.run { firstOrNull { it.network == current && it.canStartChat() } ?: firstOrNull { it.canStartChat() } ?: firstOrNull { it.network == current } ?: first() }.network
    }

    private var notice: String? = null
    private var errorShown: String? = null
    private lateinit var rows: ArrayAdapter<String>

    /** What the rows are for, in the same order. */
    private var shown = emptyList<Person>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.new_chat)
        // Turned over, or brought back after the process was killed: the first finds where it was.
        chat = state?.getString(TOKEN)?.let(NewChat::find) ?: NewChat.start(network)
        val chat = chat!!

        rows = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextAppearance(R.style.TextAppearance_App_Body)
                    setTextColor(Look.of(context).palette.onSurface)
                    minHeight = resources.getDimensionPixelSize(R.dimen.row_min_height)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPaddingRelative(resources.getDimensionPixelSize(R.dimen.space_l), 0, resources.getDimensionPixelSize(R.dimen.space_l), 0)
                }
        }
        findViewById<ListView>(R.id.results).apply {
            adapter = rows
            setOnItemClickListener { _, _, position, _ -> choose(shown[position]) }
        }
        findViewById<Spinner>(R.id.account).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (settingAccount) return
                val next = accounts.getOrNull(position)?.first ?: return
                val before = chat?.network
                if (chat?.useNetwork(next) != true) showAccount() else if (next != before) refresh()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        findViewById<Button>(R.id.mode_person).setOnClickListener { setMode(NewChat.Mode.PERSON) }
        findViewById<Button>(R.id.mode_group).setOnClickListener { setMode(NewChat.Mode.GROUP) }

        // Nothing watches the search text: only a submit asks the engine.
        findViewById<EditText>(R.id.query).setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                submit()
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.search).setOnClickListener { submit() }

        findViewById<EditText>(R.id.group_name).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(text: Editable?) = render()
        })
        findViewById<Button>(R.id.create_group).setOnClickListener { create() }
        findViewById<Button>(R.id.make_again).setOnClickListener { chat.makeAgain() }

        chat.listener = ::render
        render()
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(TOKEN, chat?.token)
    }

    override fun onDestroy() {
        chat?.let {
            it.listener = null
            // Leaving for good ends it. A turn of the screen does not.
            if (isFinishing) it.discard()
        }
        super.onDestroy()
    }

    override fun load(inbox: Inbox, halted: String): NewChatState {
        val on = networkIn(inbox)
        val sources = inbox.sources
        return NewChatState(
            on,
            inbox.source(on).groupNotice,
            if (sources.size > 1) sources.filter { it.network == on || it.canStartChat() }.map { it.network to it.label } else emptyList(),
        )
    }

    override fun show(data: NewChatState) {
        chat?.settle(data.network)
        // The owner moved to another network while this was loading: what it says is about the one before.
        if (network != data.network) refresh()
        notice = data.notice
        accounts = data.accounts
        showAccount()
        render()
    }

    /** The network is named, even when only one works now, unless the app has no other. */
    private fun showAccount() {
        val spinner = findViewById<Spinner>(R.id.account)
        for (view in listOf<View>(spinner, findViewById(R.id.account_label))) view.visibility = if (accounts.isEmpty()) View.GONE else View.VISIBLE
        if (accounts.isEmpty()) return
        val names = accounts.map { it.second }
        val current = accounts.indexOfFirst { it.first == network }.coerceAtLeast(0)
        val shownNames = (0 until (spinner.adapter?.count ?: 0)).map { spinner.adapter.getItem(it) }
        if (shownNames == names && spinner.selectedItemPosition == current) return
        settingAccount = true
        if (shownNames != names) {
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        }
        spinner.setSelection(current)
        // The selection is reported after this returns.
        spinner.post { settingAccount = false }
    }

    private fun setMode(mode: NewChat.Mode) {
        chat?.mode = mode
        render()
    }

    private fun name() = findViewById<EditText>(R.id.group_name).text.toString()

    /** True, with the reason on screen, if the network does not take requests. */
    private fun blocked(): Boolean {
        if (halted == "") return false
        chat?.refuse(Halts.headline(halted, accounts.firstOrNull { it.first == network }?.second ?: networkLabel(network)))
        return true
    }

    private fun submit() {
        val chat = chat ?: return
        if (blocked()) return
        if (chat.search(applicationContext, findViewById<EditText>(R.id.query).text.toString())) LastNetwork(this).network = chat.network
    }

    private fun choose(person: Person) {
        val chat = chat ?: return
        when (chat.mode) {
            NewChat.Mode.GROUP -> chat.toggle(person)
            NewChat.Mode.PERSON -> if (!blocked()) chat.start(applicationContext, person)
        }
    }

    /** Makes the group once however often it is asked for. */
    internal fun create() {
        val chat = chat ?: return
        // The notice is said before the group is made, so a group is never made without it on screen.
        if (notice == null || !chat.canCreate(name()) || blocked()) return
        chat.create(applicationContext, name())
    }

    private fun render() {
        val chat = chat ?: return
        val group = chat.mode == NewChat.Mode.GROUP
        for ((id, mode) in listOf(R.id.mode_person to NewChat.Mode.PERSON, R.id.mode_group to NewChat.Mode.GROUP)) {
            findViewById<Button>(id).apply {
                isSelected = chat.mode == mode
                look.choice(this, chat.mode == mode)
            }
        }
        findViewById<View>(R.id.group_box).visibility = if (group) View.VISIBLE else View.GONE
        // The group's form is longer: with less room the search for its people would be below the edge.
        findViewById<HeaderScrollView>(R.id.search_box_scroll).maxShare = if (group) 0.6f else HeaderScrollView.MAX_SHARE
        findViewById<TextView>(R.id.group_notice).text = notice?.let { "This group is $it" } ?: ""
        findViewById<TextView>(R.id.group_hint).text = when {
            chat.locked -> getString(R.string.thread_this_group_may_exist_already)
            else -> getString(R.string.thread_a_group_needs_a_name, chat.picked.size)
        }
        findViewById<Button>(R.id.make_again).visibility = if (chat.locked) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.create_group).isEnabled =
            notice != null && halted == "" && chat.canCreate(name())
        findViewById<Button>(R.id.search).isEnabled = !chat.searching

        findViewById<TextView>(R.id.status).text = when {
            chat.making -> if (group) getString(R.string.thread_making_the_group) else getString(R.string.thread_starting_the_chat)
            chat.searching -> getString(R.string.thread_searching)
            chat.searched != null && chat.results.isEmpty() -> getString(R.string.thread_no_one_was_found)
            else -> ""
        }
        // Only a change is shown, so that what the screen's own load said is not wiped by a redraw.
        if (chat.error != errorShown) {
            errorShown = chat.error
            showError(chat.error?.let { IllegalStateException(it) })
        }

        // The people picked stay in the list, found again or not, so that any of them can be taken out.
        shown = if (group) chat.results + chat.picked.values.filter { p -> chat.results.none { it.id == p.id } } else chat.results
        rows.clear()
        rows.addAll(shown.map { (if (group && it.id in chat.picked) CHECKED else "") + it.name.ifEmpty { UNNAMED } })

        chat.opened?.let {
            chat.opened = null
            startActivity(ThreadActivity.intent(this, it.key, it.name))
            finish()
        }
    }
}
