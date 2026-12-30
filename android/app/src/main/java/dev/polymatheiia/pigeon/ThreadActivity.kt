package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView

/** What a thread screen shows: [chat] is null once it is gone. [complete] means [messages] reaches back over everything the screen has loaded, so nothing older is kept. */
class ThreadState(
    val chat: Chat?,
    val label: String,
    val messages: List<Message>,
    val complete: Boolean = false,
    /** What a voice message is recorded as in this chat. A person's thread has [voices] instead. */
    val voice: VoiceFormat = VoiceFormat.M4A,
    /** What deleting this chat's request does, in the network's own words. */
    val deleteNote: String = "",
    /** The person's row and where a reply may go, when the thread is one person's across networks. */
    val row: PersonRow? = null,
    val targets: ReplyTargets? = null,
    /** What each network is called. */
    val labels: Map<String, String> = emptyMap(),
    /** Why each network of a person's chats has stopped, "" where it runs. */
    val stops: Map<String, String> = emptyMap(),
    /** What each network of a person's chats takes a voice message as, and which of them take a scheduled send. */
    val voices: Map<String, VoiceFormat> = emptyMap(),
    val schedulers: Set<String> = emptySet(),
    /** Whether there may be messages older than what the screen then shows. */
    val mayHaveOlder: Boolean = true,
    /** Some chat of the person's is not known to be encrypted or not. */
    val secrecyUnknown: Boolean = false,
)

class ThreadActivity : Screen<ThreadState>() {
    private lateinit var key: ChatKey

    /** The person whose merged thread this is, 0 for the thread of one chat. */
    private var person = 0L

    /** Whose messages the thread shows, in a person's thread. */
    private var members = emptyList<ChatKey>()

    /** The messages of the chat, or of the person's chats, as they are paged and merged. */
    private lateinit var thread: ChatThread


    private var labels = emptyMap<String, String>()

    /** The chats of the person, as the last load said. */
    private var rowMembers = emptyList<Chat>()
    private lateinit var messages: MessageAdapter
    private val personMenu: ThreadPersonMenu by lazy {
        ThreadPersonMenu(this, key, { intent.getStringExtra(NAME).orEmpty() }, person, { rowMembers }, { labels }, ::showError, ::refresh, ::finish, { callMenu.menuItems() + simplexMenu(this, rowMembers.ifEmpty { listOfNotNull(chat) }.map { it.key }, ::describe, ::showError) })
    }
    private val callMenu: ThreadCallMenu by lazy {
        ThreadCallMenu(this, person, { rowMembers.ifEmpty { listOfNotNull(chat) } }, { labels }, ::showError)
    }
    private val composer: ThreadComposer by lazy {
        ThreadComposer(this, key, person, ::sendSource, ::sourceOf, { canSend }, ::takesScheduled, ::showError, ::refresh, ::targetMoved)
    }
    private val attachments: ThreadAttachments by lazy {
        ThreadAttachments(this, key, { composer.target ?: key }, ::sendSource, { canSend }, ::voiceFormat, ::showError, ::refresh, ::offersAnotherTarget)
    }
    private val paging: ThreadPaging by lazy {
        ThreadPaging(
            this, list, thread, media, { shown }, ::display, { halted }, ::refOf, ::showError,
            { rereadLoaded = true; refresh() },
        )
    }
    private val messageMenu: ThreadMessageMenu by lazy { ThreadMessageMenu(this, key.network, ::sourceOf, ::showError, ::refresh, { composer.startReply(it) }, { composer.startEdit(it) }) }
    private lateinit var threadLook: ThreadLook
    private val background = ThreadBackgroundController(this)
    private lateinit var list: ListView
    internal lateinit var media: MediaRows
        private set

    /** Replaced whole on the main thread, and read by the loads in the background. */
    @Volatile private var shown = emptyList<Message>()
    private val replaced = HashSet<MessageRef>()
    private var markedRead: Pair<ChatKey?, String>? = null
    private var resumed = false

    /** A message a search found, to open the thread at, until the list has been put there. */
    private var focusID = ""
    private var focusMS = 0L

    private var canSend = false

    /** What the last load said; nothing is marked read before the first one. */
    private var chat: Chat? = null
    private var label = ""
    private var voice = VoiceFormat.M4A

    private var deleteNote = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.thread)
        key = ChatKey(intent.getStringExtra(NETWORK) ?: return finish(), intent.getStringExtra(CHAT_ID) ?: return finish())
        person = intent.getLongExtra(PERSON, 0)
        thread = if (person != 0L) ChatThread(emptyList()) else ChatThread(listOf(key), stamped = false)
        findViewById<TextView>(R.id.title).text = intent.getStringExtra(NAME).orEmpty().ifEmpty { UNNAMED }
        focusID = intent.getStringExtra(FOCUS_ID).orEmpty()
        focusMS = intent.getLongExtra(FOCUS_MS, 0)

        findViewById<Button>(R.id.accept).setOnClickListener { button ->
            button.isEnabled = false
            showError(null)
            Engine.call(this, { source(it).acceptRequest(key.id) }) { result ->
                button.isEnabled = true
                result.onFailure(::showError)
                if (result.isSuccess) refresh()
            }
        }
        findViewById<Button>(R.id.delete_request).setOnClickListener { confirmDelete() }

        media = MediaRows(this, ::refOf, ::showError, ::refresh, ::dropReplaced)
        messages = MessageAdapter(this, media, ::openLink, { paging.scrollTo(it) }, { messageMenu.show(it) }, ::declineCall, ::askIdentity)
        list = findViewById(R.id.messages)
        threadLook = ThreadLook.of(this)
        messages.look = threadLook
        applyLook()
        list.adapter = messages
        paging.bind()
        attachments.bind(state)
        composer.bind(state)
        findViewById<View>(R.id.more).setOnClickListener { if (chat?.isGroup == true) showSimplexMenu(this, key, ::showError) else personMenu.show() }
        findViewById<View>(R.id.call).setOnClickListener { callMenu.press() }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.more).tooltipText = getString(R.string.more)
    }

    override val network get() = key.network

    /** The owner may have changed the look on the settings screen since this one was left. */
    private fun refreshLook() {
        val fresh = ThreadLook.of(this)
        val changed = fresh.palette != threadLook.palette || fresh.radiusDp != threadLook.radiusDp || fresh.networkColours != threadLook.networkColours
        val picture = fresh.background is ThreadBackground.Picture
        if (!changed && fresh.background == threadLook.background && !picture) return
        threadLook = fresh
        messages.look = fresh
        applyLook()
        if (changed) messages.notifyDataSetChanged()
    }

    /** Paints what is behind the messages and the bars of this screen. The text over a picture stays inside bubbles and pills. */
    private fun applyLook() {
        val p = threadLook.palette
        background.apply(threadLook)
        composer.paint(p)
        paintBar(p)
    }

    /** The title bar's icons take the text colour and a round ripple; the networks line is muted. */
    private fun paintBar(p: Palette) {
        findViewById<TextView>(R.id.title).setTextColor(p.onSurface)
        findViewById<TextView>(R.id.via).setTextColor(p.muted)
        findViewById<TextView>(R.id.secrecy).setTextColor(p.muted)
        for (id in listOf(R.id.back, R.id.call, R.id.more)) findViewById<android.widget.ImageButton>(id).apply {
            imageTintList = android.content.res.ColorStateList.valueOf(p.onSurface)
            background = Ui.ripple(null, p)
        }
    }

    override fun onResume() {
        refreshLook()
        // Behind the lock nobody sees it: it is not read, and its messages still notify.
        if (!AppLock.locked(this)) seen()
        super.onResume()
    }

    override fun onUnlocked() {
        seen()
        super.onUnlocked()
    }

    private fun seen() {
        resumed = true
        Engine.onScreen = key
        Engine.onScreenPerson = members.toSet()
    }

    override fun onPause() {
        resumed = false
        if (Engine.onScreen == key) Engine.onScreen = null
        Engine.onScreenPerson = emptySet()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        attachments.save(outState)
        composer.save(outState)
    }

    override fun onStop() {
        media.stopPlayback()
        // The microphone is not kept while the screen is away.
        attachments.stop()
        super.onStop()
    }

    override fun onDestroy() {
        composer.close()
        attachments.stop()
        media.close()
        super.onDestroy()
    }

    @Deprecated("The results are the picked item, the picture and the place a file was saved to.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!attachments.onResult(requestCode, resultCode, data)) media.onResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        attachments.onPermission(requestCode, results)
    }

    /** Progress changes one row: it must not reload the thread. */
    override fun onEvent(event: SourceEvent) {
        if (event.type == "progress") {
            media.progress(MessageRef(event.key.network, event.messageID), event.status)
            return
        }
        // An unsend or an edit of a message in an older page: only a look at that range shows it.
        val id = event.messageID
        if (id.isNotEmpty() && shown.any { it.id == id }) rereadLoaded = true
        super.onEvent(event)
    }

    /** Turns down the ringing call of [message] on its network. A refusal is said on the screen; the line changes with the engine's event. */
    private fun declineCall(message: Message) {
        showError(null)
        Engine.call(this, { api ->
            val control = sourceOf(api, message).calls ?: throw UnsupportedOperationException(getString(R.string.call_cannot_decline))
            control.decline(message.id, message.call?.video == true)
        }) { result -> result.onFailure(::showError) }
    }

    private fun askIdentity(message: Message) {
        val network = message.chat?.network ?: key.network
        if (Accounts.kindOf(network)?.hasIdentities != true) return
        android.app.AlertDialog.Builder(this)
            .setMessage(R.string.matrix_accept_identity_ask)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.matrix_accept_identity) { _, _ ->
                showError(null)
                Engine.call(this, { api -> sourceOf(api, message).acceptIdentity(message.id) }) { result -> result.onFailure(::showError) }
            }
            .showThemed()
    }

    private fun source(api: EngineApi) = Engine.inbox(api).source(key.network)

    /**
     * The source a send to [to] goes through. In a person's thread the engine first checks that the chat is the
     * person's: a send to another person, or on a network the thread does not show, is refused.
     */
    private fun sendSource(api: EngineApi, to: ChatKey): Source {
        if (person != 0L) api.checkReplyTarget(person, to.network, to.id)
        return Engine.inbox(api).source(to.network)
    }

    private fun loadPerson(inbox: Inbox): ThreadState {
        val row = inbox.rows().first.firstOrNull { it.personID == person }
            ?: return ThreadState(null, "", emptyList())
        val chats = row.members.map { it.key }
        // A chat whose snooze ended sits at the top until it is opened: now it is.
        inbox.organise().let { state -> chats.filter { state.snoozed[it]?.second == true }.forEach { runCatching { inbox.unsnooze(it) } } }
        val targets = inbox.replyTargets(person)
        thread.chats = chats
        val newest = thread.newest(inbox).messages
        val labels = inbox.sources.associate { it.network to it.label }
        val oldest = shown.firstOrNull()?.timestampMS
        var all = newest
        var complete = false
        if (rereadLoaded) {
            rereadLoaded = false
            if (oldest != null) {
                all = thread.through(inbox, newest, oldest)
                complete = true
            }
        }
        val stops = chats.map { it.network }.distinct().associateWith { runCatching { inbox.source(it).state().stopped }.getOrDefault("") }
        // For every network the reply may go to: the chip moves without a load.
        val voices = chats.map { it.network }.distinct().associateWith { runCatching { inbox.source(it).voice }.getOrDefault(VoiceFormat.M4A) }
        val schedulers = chats.map { it.network }.filter { runCatching { inbox.source(it).schedules != null }.getOrDefault(false) }.toSet()
        return ThreadState(row.primary, labels[row.primary.key.network].orEmpty(), all, complete, row = row, targets = targets, labels = labels, stops = stops, voices = voices, schedulers = schedulers,
            mayHaveOlder = thread.mayHaveOlder(inbox, shown + all), secrecyUnknown = secrecyUnknown(inbox, row))
    }

    /** The engine's rows do not carry this, so the chats' own source is asked. */
    private fun secrecyUnknown(inbox: Inbox, row: PersonRow): Boolean =
        row.shown.filter { Accounts.kindOf(it.key.network)?.hasIdentities == true }.groupBy { it.key.network }.any { (network, chats) ->
            val keys = chats.map { it.key }
            runCatching { inbox.chatsOf(network) }.getOrDefault(emptyList()).any { it.encryptionUnknown && it.key in keys }
        }

    private var stops = emptyMap<String, String>()

    /** Whether the network of this chat takes scheduled messages, as of the last load. */
    @Volatile private var scheduling = false

    private var voices = emptyMap<String, VoiceFormat>()
    private var schedulers = emptySet<String>()

    /** A voice message is recorded as the network the send goes to takes it. */
    private fun voiceFormat(): VoiceFormat = if (person != 0L) voices[composer.target?.network] ?: VoiceFormat.M4A else voice

    private fun takesScheduled(): Boolean = if (person != 0L) composer.target?.network in schedulers else scheduling

    override fun load(inbox: Inbox, halted: String): ThreadState {
        if (person != 0L) return loadPerson(inbox)
        val source = inbox.source(key.network)
        scheduling = source.schedules != null
        // A chat whose snooze ended sits at the top until it is opened: now it is.
        if (inbox.organise().snoozed[key]?.second == true) runCatching { inbox.unsnooze(key) }
        val chat = inbox.chatsOf(key.network).firstOrNull { it.key == key }
        val newest = thread.newest(inbox).messages
        fun state(messages: List<Message>, complete: Boolean = false) = ThreadState(
            chat, source.label, messages, complete, voice = source.voice, deleteNote = source.requestDeleteNote,
            mayHaveOlder = thread.mayHaveOlder(inbox, shown + messages),
        )
        // Page back until the found message is covered, so that nothing is skipped between it and the newest.
        if (focusID.isNotEmpty() && focusMS > 0) return state(thread.through(inbox, newest, focusMS), complete = true)
        if (!rereadLoaded) return state(newest)
        rereadLoaded = false
        // Page back until the oldest message the screen shows is covered.
        val oldest = shown.firstOrNull()?.timestampMS ?: return state(newest)
        return state(thread.through(inbox, newest, oldest), complete = true)
    }

    @Volatile private var rereadLoaded = false

    override fun show(data: ThreadState) {
        chat = data.chat ?: return finish()
        label = data.label
        voice = data.voice
        messages.shares = Accounts.kindOf(key.network)?.sharesPosts == true
        // In a chat with one person every message is theirs or the owner's: the name is in the title bar.
        messages.group = chat?.isGroup == true
        data.row?.let { showPerson(it, data) }
        // Groups are not linked; a request is first accepted or deleted.
        findViewById<View>(R.id.more).visibility = if ((chat?.isGroup == false || Accounts.kindOf(key.network)?.hasGroupMenu == true) && chat?.request == false) View.VISIBLE else View.GONE
        // A call is to a person: not to a group, and not to a stranger whose request is not accepted.
        if (chat?.isGroup == false && chat?.request == false) callMenu.bind(findViewById(R.id.call)) else findViewById<View>(R.id.call).visibility = View.GONE
        findViewById<TextView>(R.id.via).apply {
            text = if (data.row != null) getString(R.string.thread_via, networksOf(data.row, data.labels)) else getString(R.string.thread_via, label)
            visibility = View.VISIBLE
        }
        findViewById<TextView>(R.id.secrecy).apply {
            val unknown = data.secrecyUnknown || (data.row == null && chat?.encryptionUnknown == true)
            text = if (unknown) "" else secrecyOf(data.row?.shown ?: listOfNotNull(chat), data.labels)
            visibility = if (unknown) View.GONE else View.VISIBLE
        }
        deleteNote = data.deleteNote.ifEmpty { getString(R.string.thread_it_is_deleted_on_too, data.label) }
        // A message request is not opened for its photos: they wait for a tap, until it is accepted.
        val wasAutomatic = media.automatic
        media.automatic = chat?.request != true
        // Keep the older pages already loaded in front of the newest one.
        val newest = data.messages.map { it.inThread }.toSet()
        val first = data.messages.firstOrNull()?.timestampMS ?: Long.MIN_VALUE
        display(if (data.complete) data.messages else shown.filter { it.timestampMS <= first && it.inThread !in newest } + data.messages)
        if (focusID.isNotEmpty()) {
            val index = shown.indexOfFirst { it.id == focusID && (it.chat ?: key) == key }
            if (index >= 0) list.post { list.setSelection(index) }
            focusID = ""
            focusMS = 0
            // A rotation would open the thread at the message again.
            intent.removeExtra(FOCUS_ID)
            intent.removeExtra(FOCUS_MS)
        }
        paging.updateOlder(data.mayHaveOlder)
        val request = chat?.request == true
        updateCanSend()
        attachments.discardIfCannotSend()
        attachments.updateComposer()
        findViewById<View>(R.id.request_box).visibility = if (halted == "" && request) View.VISIBLE else View.GONE
        attachments.updateControls()
        markRead()
        if (media.automatic && !wasAutomatic) list.post { paging.syncVisibleMedia() }
    }

    /**
     * A person's thread obeys the stop of the network the reply goes to, not of the chat it was opened from. While a
     * voice message is recorded that is the network it was started for.
     */
    private fun updateCanSend() {
        val to = attachments.recordingFor ?: composer.target
        val stopped = if (person != 0L) stops[to?.network].orEmpty() else halted
        canSend = chat != null && stopped == "" && chat?.request != true && (person == 0L || to != null)
    }

    /** The chip can still be moved where the chosen network has stopped and another of the person's runs. */
    private fun offersAnotherTarget(): Boolean =
        person != 0L && chat?.request == false && composer.target != null && stops.values.any { it == "" }

    /** The chip moved, without a load: what may be sent follows it. */
    private fun targetMoved() {
        updateCanSend()
        attachments.discardIfCannotSend()
        attachments.updateComposer()
    }

    /** Whether the networks can read these chats. Where only some can, the ones that cannot are named. */
    private fun secrecyOf(chats: List<Chat>, labels: Map<String, String>): String {
        if (chats.all { it.encrypted }) return getString(R.string.thread_encrypted)
        if (chats.none { it.encrypted }) return getString(R.string.thread_not_encrypted)
        val whole = chats.groupBy { it.key.network }.filterValues { all -> all.all { it.encrypted } }.keys
        // One network may hold a plain and an encrypted chat with the same person.
        if (whole.isEmpty() || chats.any { it.encrypted && it.key.network !in whole }) return getString(R.string.thread_partly_encrypted)
        return resources.getQuantityString(R.plurals.thread_only_encrypted, whole.size, whole.joinToString(", ") { labels[it] ?: networkLabel(it) })
    }

    private fun networksOf(row: PersonRow, labels: Map<String, String>) =
        row.shown.map { labels[it.key.network] ?: networkLabel(it.key.network) }.distinct().joinToString(", ")

    private fun showPerson(row: PersonRow, data: ThreadState) {
        members = row.members.map { it.key }
        rowMembers = row.members
        labels = data.labels
        composer.labels = data.labels
        messages.labels = data.labels
        findViewById<TextView>(R.id.title).text = row.name.ifEmpty { UNNAMED }
        if (resumed) Engine.onScreenPerson = members.toSet()
        val targets = data.targets ?: return
        stops = data.stops
        voices = data.voices
        schedulers = data.schedulers
        composer.setTargets(targets, stops)
    }

    /** Which of a person's chats is meant: its account, and its name where the account has more than one of them. */
    private fun describe(of: ChatKey): String {
        val account = labels[of.network] ?: networkLabel(of.network)
        if (rowMembers.count { it.key.network == of.network } < 2) return account
        return getString(R.string.sx_menu_of, account, rowMembers.firstOrNull { it.key == of }?.name.orEmpty())
    }

    private fun refOf(message: Message) = MessageRef(message.chat?.network ?: key.network, message.id)

    /** An action goes to the network of the message it is on. */
    private fun sourceOf(api: EngineApi, message: Message) =
        Engine.inbox(api).source(message.chat?.network ?: key.network)

    /** Sends what the owner picked, once however often it is asked for. */
    internal fun sendUri(uri: Uri, asFile: Boolean) = attachments.sendUri(uri, asFile)

    private fun confirmDelete() {
        val leave = if (chat?.isGroup == true) " You will leave the group." else ""
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.thread_delete_this_request, deleteNote, leave))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.delete_request)) { _, _ ->
                showError(null)
                Engine.call(this, { source(it).deleteRequest(key.id) }) { result ->
                    result.fold({ finish() }, ::showError)
                }
            }
            .showThemed()
    }

    /** A retried message has a new ID: the pages kept in front of the newest one must not keep the old. */
    private fun dropReplaced(of: MessageRef) {
        replaced += of
        display(shown)
    }

    /** Opens a link the network's own app or site shows better than this one: nothing here fetches the page. */
    private fun openLink(link: String) {
        try {
            startLink(this, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: android.content.ActivityNotFoundException) {
            showError(IllegalStateException(getString(R.string.thread_no_app_can_open_this)))
        }
    }

    private fun display(all: List<Message>) {
        val last = shown.lastOrNull()?.inThread
        shown = all.filter { refOf(it) !in replaced }
        // What came in after the newest message that was already here; the first showing and older pages are not "new".
        val at = if (last == null) -1 else shown.indexOfFirst { it.inThread == last }
        messages.fresh = if (at >= 0) shown.drop(at + 1).map { it.inThread }.toSet() else emptySet()
        messages.setNotifyOnChange(false)
        messages.clear()
        messages.rows = ThreadRows.build(shown, System.currentTimeMillis())
        messages.addAll(shown)
        messages.notifyDataSetChanged()
    }

    private fun markRead() {
        // A request stays unanswered until accepted: a receipt would tell its
        // sender that it was seen.
        if (!resumed || chat?.request != false) return
        val incoming = shown.lastOrNull { !it.fromMe && it.notice == "" }?.inThread
        if (incoming == null) {
            // Messenger can say that a chat is unread without giving its messages: only the mark says so then.
            if (chat?.unread != true && rowMembers.none { it.unread }) return
        } else if (incoming == markedRead) {
            return
        }
        markedRead = incoming
        // When stopped this only clears the mark here, and then fails.
        val stopped = halted != ""
        val unread = thread.unread(rowMembers)
        Engine.call(this, { api ->
            // Every chat the thread shows is read, and each network told.
            thread.markRead(Engine.inbox(api), unread)
        }) { result ->
            if (stopped) return@call
            result.onFailure {
                markedRead = null
                showError(it)
            }
        }
    }

    companion object {
        /** Starts a link's screen. Tests put a hook here, so that nothing is launched. */
        val defaultStartLink: (Context, Intent) -> Unit = { context, intent -> context.startActivity(intent) }
        var startLink: (Context, Intent) -> Unit = defaultStartLink

        private const val NETWORK = "network"
        private const val CHAT_ID = "chatID"
        private const val PERSON = "person"
        private const val NAME = "name"
        private const val EDITING = "editing"
        private const val REPLYING = "replying"
        private const val TARGET_NETWORK = "targetNetwork"
        private const val TARGET_ID = "targetID"
        private const val CHOSEN = "chosen"

        private const val FOCUS_ID = "focusID"
        private const val FOCUS_MS = "focusMS"

        /** The thread of a person with more than one chat: their messages in one order. */
        fun personIntent(context: Context, row: PersonRow): Intent =
            intent(context, row.primary.key, row.name).putExtra(PERSON, row.personID)

        /** focusID: a message to open the thread at, found by a search. */
        fun intent(context: Context, key: ChatKey, name: String, focusID: String = "", focusMS: Long = 0): Intent =
            Intent(context, ThreadActivity::class.java)
                .putExtra(NETWORK, key.network).putExtra(CHAT_ID, key.id).putExtra(NAME, name)
                .putExtra(FOCUS_ID, focusID).putExtra(FOCUS_MS, focusMS)
    }
}
