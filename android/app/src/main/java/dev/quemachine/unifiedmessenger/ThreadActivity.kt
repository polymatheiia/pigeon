package dev.quemachine.unifiedmessenger

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.graphics.Bitmap
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Gravity
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import org.json.JSONObject
import java.io.File

/** What a thread screen shows: [chat] is null once it is gone. [complete] means [messages] reaches back over everything the screen has loaded, so nothing older is kept. */
class ThreadState(
    val chat: Chat?,
    val label: String,
    val messages: List<Message>,
    val complete: Boolean = false,
    /** What a voice message is recorded as in this chat. */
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
)

class ThreadActivity : Screen<ThreadState>(), Drafts.Screen {
    private lateinit var key: ChatKey

    /** The person whose merged thread this is, 0 for the thread of one chat. */
    private var person = 0L

    /** Whose messages the thread shows, in a person's thread. */
    private var members = emptyList<ChatKey>()

    /** The messages of the chat, or of the person's chats, as they are paged and merged. */
    private lateinit var thread: ChatThread

    /** Which network each shown message of a person's thread came in on, for what is asked of it. */
    private val owners = mutableMapOf<String, String>()

    /** Where a send goes in a person's thread, and the choices. It does not move while a draft is typed. */
    private var target: ChatKey? = null
    private var choices = emptyList<Chat>()
    private var chosen = false
    private var labels = emptyMap<String, String>()

    /** The chats of the person, as the last load said. */
    private var rowMembers = emptyList<Chat>()
    private lateinit var messages: MessageAdapter
    private lateinit var threadLook: ThreadLook
    private lateinit var list: ListView
    internal lateinit var media: MediaRows
        private set
    private var syncPosted = false

    /** Replaced whole on the main thread, and read by the loads in the background. */
    @Volatile private var shown = emptyList<Message>()
    private val replaced = mutableSetOf<String>()
    private var loadingOlder = false
    private var atStart = false
    private var markedRead: String? = null
    private var resumed = false

    /** A message a search found, to open the thread at, until the list has been put there. */
    private var focusID = ""
    private var focusMS = 0L

    private lateinit var recorder: Recorder
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val seconds = recorder.elapsed() / 1000
            findViewById<TextView>(R.id.recording_time).text = "Recording %d:%02d".format(seconds / 60, seconds % 60)
            main.postDelayed(this, 250)
        }
    }

    /** The file the camera app is filling. */
    private var camera: File? = null

    /** A picker, the camera or a permission dialog is open. */
    private var asking = false
    private var canSend = false

    /** What the last load said; nothing is marked read before the first one. */
    private var chat: Chat? = null
    private var label = ""
    private var voice = VoiceFormat.M4A

    /** What the recording that is going on is made as, whatever the chat says by the time it ends. */
    private var recordingAs = VoiceFormat.M4A
    private var deleteNote = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.thread)
        key = ChatKey(intent.getStringExtra(NETWORK) ?: return finish(), intent.getStringExtra(CHAT_ID) ?: return finish())
        fitComposer()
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

        media = MediaRows(this, { id -> owners[id] ?: key.network }, ::showError, ::refresh, ::dropReplaced)
        messages = MessageAdapter(this, media, ::openLink, ::scrollTo, ::showMessageMenu)
        list = findViewById(R.id.messages)
        threadLook = ThreadLook.of(this)
        messages.look = threadLook
        applyLook()
        list.adapter = messages
        findViewById<View>(R.id.load_older).setOnClickListener { loadOlder() }
        loadOlderOnPullAtTop()
        syncMediaWithScreen()
        recorder = Recorder(this)
        // What the camera was told to write must be kept before the old copies go.
        camera = state?.getString(CAMERA)?.let { Captures.hold(this, File(it)) }
        Captures.sweep(this)
        findViewById<View>(R.id.attach).setOnClickListener { chooseAttachment() }
        findViewById<View>(R.id.mic).setOnClickListener { startRecording() }
        findViewById<View>(R.id.record_stop).setOnClickListener { finishRecording() }
        findViewById<View>(R.id.record_cancel).setOnClickListener { discardRecording() }
        if (state != null) {
            editing = state.getBundle(EDITING)?.let(::messageOf)
            replyTo = state.getBundle(REPLYING)?.let(::messageOf)
            state.getString(TARGET_NETWORK)?.let { target = ChatKey(it, state.getString(TARGET_ID).orEmpty()) }
            chosen = state.getBoolean(CHOSEN)
            showAction()
        }
        updateControls()
        findViewById<View>(R.id.more).setOnClickListener { showMenu() }
        findViewById<View>(R.id.target).apply {
            visibility = if (person != 0L) View.VISIBLE else View.GONE
            setOnClickListener { chooseTarget() }
        }
        findViewById<View>(R.id.action_cancel).setOnClickListener {
            if (editing != null) findViewById<EditText>(R.id.text).text.clear()
            clearAction()
        }

        val input = findViewById<EditText>(R.id.text)
        Drafts.attach(slot, this)
        // Read now: opening the thread reads the chat, which takes the notification away.
        Notifier.unsentText(this, if (person != 0L) Slot.Person(person) else Slot.Chat(key))?.let(input::append)
        findViewById<Button>(R.id.send).setOnClickListener {
            val text = input.text.toString()
            if (text.isBlank()) return@setOnClickListener
            // Cleared at once, so that a second tap cannot send it again.
            input.text.clear()
            showError(null)
            val replying = replyTo
            val editing = editing
            val to = target ?: key
            clearAction()
            Engine.call(this, { api ->
                when {
                    editing != null -> { sourceOf(api, editing).edit(editing.id, text); "" }
                    replying != null -> {
                        // The reply goes to the chat of the message it answers, so that chat is the one checked and woken.
                        val at = replying.chat ?: to
                        if (person != 0L) api.checkReplyTarget(person, at.network, at.id)
                        sourceOf(api, replying).reply(replying.id, text).also { Engine.inbox(api).sent(at) }
                    }
                    else -> sendSource(api, to).send(to.id, text).also { Engine.inbox(api).sent(to) }
                }
            }) { result ->
                // The answer may come after this screen is gone: the draft goes to whichever shows the chat now.
                result.onFailure { Drafts.failed(slot, Drafts.Draft(text, replying, editing, it)) }
                // Sent, the draft is gone: the next message may move the chip again.
                if (result.isSuccess && input.text.isEmpty()) chosen = false
                if (!isDestroyed) refresh()
            }
        }
        // A long press on Send is not seen by a screen reader: it is named as an action of the button.
        Ui.longPressAction(findViewById<Button>(R.id.send), "Send at a chosen time") { scheduleFromSend() }
        findViewById<Button>(R.id.send).setOnLongClickListener { scheduleFromSend(); true }
    }

    /** A long press on Send picks the time: the message goes to this chat, on this network, then. */
    private fun scheduleFromSend() {
        val input = findViewById<EditText>(R.id.text)
        val text = input.text.toString()
        if (text.isBlank() || !canSend || !scheduling) return
        TimePick.pick(this, "Send at") { at ->
            // Cleared at once, so that a second tap cannot schedule it twice.
            if (input.text.toString() != text) return@pick
            input.text.clear()
            showError(null)
            val to = target ?: key
            Engine.call(this, { api -> sendSource(api, to).scheduler().schedule(to.id, text, at) }) { result ->
                result.fold({
                    android.widget.Toast.makeText(this, "Scheduled", android.widget.Toast.LENGTH_SHORT).show()
                }, { Drafts.failed(slot, Drafts.Draft(text, null, null, it)) })
            }
        }
    }

    override val network get() = key.network

    /** At a large font the three buttons would leave the box no room: they go under it, and the box takes the width. */
    private fun fitComposer() {
        if (resources.configuration.fontScale < 1.3f) return
        val row = findViewById<LinearLayout>(R.id.composer_row)
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for (id in listOf(R.id.attach, R.id.mic, R.id.send)) {
            val button = findViewById<View>(id)
            row.removeView(button)
            if (id == R.id.mic) buttons.addView(android.widget.Space(this), LinearLayout.LayoutParams(0, 0, 1f))
            buttons.addView(button)
        }
        row.orientation = LinearLayout.VERTICAL
        findViewById<View>(R.id.text).layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        row.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private val slot get() = if (person != 0L) Slot.Person(person) else Slot.Chat(key)

    override fun giveBack(draft: Drafts.Draft) {
        val input = findViewById<EditText>(R.id.text)
        if (input.text.isEmpty()) input.setText(draft.text)
        this.replyTo = draft.replyTo
        this.editing = draft.editing
        showAction()
        showError(draft.error)
    }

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
    private var pictureAsk = 0

    private fun applyLook() {
        val p = threadLook.palette
        val area = findViewById<View>(R.id.thread_area)
        val picture = findViewById<ImageView>(R.id.thread_background)
        val cover = findViewById<View>(R.id.thread_cover)
        val plan = threadLook.background
        if (plan is ThreadBackground.Picture) {
            // The picture is read and decoded off the main thread; until it is there the plain surface shows.
            area.setBackgroundColor(p.surface)
            cover.setBackgroundColor(ColorUtils.setAlphaComponent(p.surface, Math.round(plan.cover * 255 / 100f)))
            fun put(bitmap: Bitmap?) {
                if (bitmap == null) {
                    picture.setImageDrawable(null); picture.visibility = View.GONE; cover.visibility = View.GONE
                } else {
                    picture.setImageBitmap(bitmap); picture.visibility = View.VISIBLE; cover.visibility = View.VISIBLE
                }
            }
            val now = BackgroundPicture.cached(this, PICTURE_EDGE)
            if (now != null) {
                put(now)
            } else {
                put(null)
                val asked = ++pictureAsk
                BackgroundPicture.loadAsync(this, PICTURE_EDGE) { bitmap -> if (!isDestroyed && asked == pictureAsk) put(bitmap) }
            }
        } else {
            pictureAsk++
            area.setBackgroundColor((plan as? ThreadBackground.Plain)?.colour ?: p.surface)
            picture.setImageDrawable(null)
            picture.visibility = View.GONE
            cover.visibility = View.GONE
        }
        findViewById<View>(R.id.action_bar).setBackgroundColor(p.surfaceContainer)
        findViewById<View>(R.id.action_strip).setBackgroundColor(p.accent)
        findViewById<TextView>(R.id.action_text).setTextColor(p.onSurface)
    }

    /** The button for older messages: there while there may be some, and not while they are loaded or the network is stopped. */
    private fun updateOlder() {
        findViewById<View>(R.id.load_older).visibility = if (!atStart && !loadingOlder && halted == "") View.VISIBLE else View.GONE
    }

    override fun onResume() {
        refreshLook()
        resumed = true
        Engine.onScreen = key
        Engine.onScreenPerson = members.toSet()
        super.onResume()
    }

    override fun onPause() {
        resumed = false
        if (Engine.onScreen == key) Engine.onScreen = null
        Engine.onScreenPerson = emptySet()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        camera?.let { outState.putString(CAMERA, it.path) }
        // What the next send is: an edit sent as a new message would be a duplicate.
        editing?.let { outState.putBundle(EDITING, it.toBundle()) }
        replyTo?.let { outState.putBundle(REPLYING, it.toBundle()) }
        target?.let { outState.putString(TARGET_NETWORK, it.network); outState.putString(TARGET_ID, it.id) }
        outState.putBoolean(CHOSEN, chosen)
    }

    /** Enough of a message to name it and to send an action to it. */
    private fun Message.toBundle() = Bundle().apply {
        putString("id", id)
        putString("senderName", senderName)
        putString("body", body)
        putLong("timestampMS", timestampMS)
        putBoolean("fromMe", fromMe)
        chat?.let { putString("network", it.network); putString("chatID", it.id) }
    }

    private fun messageOf(bundle: Bundle) = Message(
        bundle.getString("id").orEmpty(), bundle.getString("senderName").orEmpty(), bundle.getString("body").orEmpty(), "",
        bundle.getLong("timestampMS"), bundle.getBoolean("fromMe"),
        chat = bundle.getString("network")?.let { ChatKey(it, bundle.getString("chatID").orEmpty()) },
    )

    override fun onStop() {
        media.stopPlayback()
        // The microphone is not kept while the screen is away.
        discardRecording()
        super.onStop()
    }

    override fun onDestroy() {
        Drafts.detach(slot, this)
        discardRecording()
        media.close()
        super.onDestroy()
    }

    @Deprecated("The results are the picked item, the picture and the place a file was saved to.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            REQUEST_GALLERY, REQUEST_FILE -> {
                asking = false
                updateControls()
                // A cancelled picker has no item.
                val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK }
                if (uri != null) sendUri(uri, asFile = requestCode == REQUEST_FILE)
            }
            REQUEST_CAMERA -> {
                asking = false
                updateControls()
                val taken = camera ?: return
                camera = null
                if (resultCode == Activity.RESULT_OK) sendCamera(taken) else Captures.drop(taken)
            }
            else -> media.onResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        if (requestCode != REQUEST_MIC) return
        asking = false
        updateControls()
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else showError(IllegalStateException("Microphone access is needed to record"))
    }

    /** Progress changes one row: it must not reload the thread. */
    override fun onEvent(event: JSONObject) {
        if (event.optString("type") == "progress") {
            media.progress(event.optString("messageID"), event.optString("status"))
            return
        }
        // An unsend or an edit of a message in an older page: only a look at that range shows it.
        val id = event.optString("messageID")
        if (id.isNotEmpty() && shown.any { it.id == id }) rereadLoaded = true
        super.onEvent(event)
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

    private fun loadPerson(api: EngineApi): ThreadState {
        val inbox = Engine.inbox(api)
        val row = inbox.rows(api).first.firstOrNull { it.personID == person }
            ?: return ThreadState(null, "", emptyList())
        val chats = row.members.map { it.key }
        // A chat whose snooze ended sits at the top until it is opened: now it is.
        inbox.organise().let { state -> chats.filter { state.snoozed[it]?.second == true }.forEach { runCatching { inbox.unsnooze(it) } } }
        val targets = inbox.replyTargets(api, person)
        thread.chats = chats
        val newest = thread.newest(inbox).messages
        val labels = inbox.sources.associate { it.network to it.label }
        val voiceOf = targets.default?.let { runCatching { inbox.source(it.network).voice }.getOrNull() } ?: VoiceFormat.M4A
        scheduling = targets.default?.let { runCatching { inbox.source(it.network).schedules != null }.getOrNull() } == true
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
        return ThreadState(row.primary, labels[row.primary.key.network].orEmpty(), all, complete, voiceOf, "", row, targets, labels, stops)
    }

    private var stops = emptyMap<String, String>()

    /** Whether the network of this chat takes scheduled messages, as of the last load. */
    @Volatile private var scheduling = false

    override fun load(api: EngineApi, halted: String): ThreadState {
        if (person != 0L) return loadPerson(api)
        val source = source(api)
        val inbox = Engine.inbox(api)
        scheduling = source.schedules != null
        // A chat whose snooze ended sits at the top until it is opened: now it is.
        if (inbox.organise().snoozed[key]?.second == true) runCatching { inbox.unsnooze(key) }
        val chat = inbox.chatsOf(key.network).firstOrNull { it.key == key }
        val newest = thread.newest(inbox).messages
        if (focusID.isNotEmpty() && focusMS > 0) {
            // Page back until the found message is covered, so that nothing is skipped between it and the newest.
            val all = thread.through(inbox, newest, focusMS)
            return ThreadState(chat, source.label, all, complete = true, voice = source.voice, deleteNote = source.requestDeleteNote)
        }
        if (!rereadLoaded) return ThreadState(chat, source.label, newest, voice = source.voice, deleteNote = source.requestDeleteNote)
        rereadLoaded = false
        // Page back until the oldest message the screen shows is covered.
        val oldest = shown.firstOrNull()?.timestampMS ?: return ThreadState(chat, source.label, newest, voice = source.voice, deleteNote = source.requestDeleteNote)
        val all = thread.through(inbox, newest, oldest)
        return ThreadState(chat, source.label, all, complete = true, voice = source.voice, deleteNote = source.requestDeleteNote)
    }

    @Volatile private var rereadLoaded = false

    override fun show(data: ThreadState) {
        chat = data.chat ?: return finish()
        label = data.label
        voice = data.voice
        messages.shares = key.network == InstagramAccount.NETWORK
        data.row?.let { showPerson(it, data) }
        // Groups are not linked; a request is first accepted or deleted.
        findViewById<View>(R.id.more).visibility = if (chat?.isGroup == false && chat?.request == false) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.via).apply {
            text = if (data.row != null) "via ${networksOf(data.row, data.labels)}" else "via $label"
            visibility = View.VISIBLE
        }
        deleteNote = data.deleteNote.ifEmpty { "It is deleted on ${data.label} too." }
        // A message request is not opened for its photos: they wait for a tap, until it is accepted.
        val wasAutomatic = media.automatic
        media.automatic = chat?.request != true
        // Keep the older pages already loaded in front of the newest one.
        val newest = data.messages.map { it.id }.toSet()
        val first = data.messages.firstOrNull()?.timestampMS ?: Long.MIN_VALUE
        display(if (data.complete) data.messages else shown.filter { it.timestampMS <= first && it.id !in newest } + data.messages)
        if (focusID.isNotEmpty()) {
            val index = shown.indexOfFirst { it.id == focusID }
            if (index >= 0) list.post { list.setSelection(index) }
            focusID = ""
            focusMS = 0
            // A rotation would open the thread at the message again.
            intent.removeExtra(FOCUS_ID)
            intent.removeExtra(FOCUS_MS)
        }
        updateOlder()
        val request = chat?.request == true
        // A person's thread obeys the stop of the network the reply goes to, not of the chat it was opened from.
        val stopped = if (person != 0L) stops[target?.network].orEmpty() else halted
        canSend = stopped == "" && !request && (person == 0L || target != null)
        // Nothing is recorded for a chat that cannot be sent to.
        if (!canSend) discardRecording()
        updateComposer()
        findViewById<View>(R.id.request_box).visibility = if (halted == "" && request) View.VISIBLE else View.GONE
        updateControls()
        markRead()
        if (media.automatic && !wasAutomatic) list.post { syncVisibleMedia() }
    }

    private fun networksOf(row: PersonRow, labels: Map<String, String>) =
        row.shown.map { labels[it.key.network] ?: networkLabel(it.key.network) }.distinct().joinToString(", ")

    private fun showPerson(row: PersonRow, data: ThreadState) {
        members = row.members.map { it.key }
        rowMembers = row.members
        labels = data.labels
        messages.labels = data.labels
        findViewById<TextView>(R.id.title).text = row.name.ifEmpty { UNNAMED }
        if (resumed) Engine.onScreenPerson = members.toSet()
        val targets = data.targets ?: return
        choices = targets.choices
        stops = data.stops
        // A chip that was moved by hand, or has a draft behind it, stays where it is while its chat still takes replies.
        val kept = target?.takeIf { current ->
            choices.any { it.key == current } && (chosen || findViewById<EditText>(R.id.text).text.isNotEmpty())
        }
        // Not a network that has stopped, while another one of the person's takes a reply.
        fun runs(key: ChatKey?) = key != null && stops[key.network].orEmpty() == ""
        target = kept ?: targets.default?.takeIf(::runs) ?: choices.firstOrNull { runs(it.key) }?.key ?: targets.default
        showTarget()
    }

    /** Linking, unlinking, and which name and picture the person has. */
    private fun showMenu() {
        val items = mutableListOf("Link to person" to { startActivity(LinkActivity.intent(this, key, intent.getStringExtra(NAME).orEmpty())) })
        if (person != 0L && rowMembers.size > 1) {
            for (member in rowMembers) {
                items += "Unlink ${describe(member, labels).substringBefore('\n')}" to { confirmUnlink(member) }
            }
            items += "Choose name" to ::chooseName
            items += "Choose picture" to ::choosePicture
        }
        AlertDialog.Builder(this)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .showThemed()
    }

    private fun confirmUnlink(member: Chat) {
        AlertDialog.Builder(this)
            .setMessage("Give ${describe(member, labels).substringBefore('\n')} a conversation of its own again? No message is lost.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unlink") { _, _ ->
                showError(null)
                Engine.call(this, { api -> api.splitChat(member.key.network, member.key.id) }) { result ->
                    // The thread is of the person who keeps the other chats, or of nobody once only one is left.
                    result.fold({ finish() }, ::showError)
                }
            }
            .showThemed()
    }

    private fun chooseName() {
        val names = rowMembers.map { it.name }.filter { it.isNotEmpty() }.distinct()
        AlertDialog.Builder(this)
            .setTitle("Name")
            .setItems(names.toTypedArray()) { _, which -> setName(names[which]) }
            .setNeutralButton("Typed name") { _, _ ->
                val input = EditText(this)
                look.paintDialogContent(input)
                AlertDialog.Builder(this)
                    .setView(input)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save") { _, _ -> setName(input.text.toString()) }
                    .showThemed()
            }
            .showThemed()
    }

    private fun setName(name: String) {
        showError(null)
        Engine.call(this, { api -> api.setPersonName(person, name) }) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }

    // Reactions, replies, editing and unsending

    /** The message the next one replies to, or the one being edited. */
    private var replyTo: Message? = null
    private var editing: Message? = null

    private fun clearAction() {
        replyTo = null
        editing = null
        showAction()
    }

    /** Reply on a message: in a person's thread the chip moves to its chat, draft or not, and shows the change. */
    private fun startReply(message: Message) {
        editing = null
        replyTo = message
        val chat = message.chat
        if (person != 0L && chat != null) {
            MessageActions.chipForReply(choices.map { it.key }, chat)?.let {
                target = it
                chosen = true
                showTarget()
            }
        }
        showAction()
    }

    private fun showAction() {
        val bar = findViewById<View>(R.id.action_bar)
        val text = findViewById<TextView>(R.id.action_text)
        val target = editing ?: replyTo
        bar.visibility = if (target == null) View.GONE else View.VISIBLE
        text.text = when {
            editing != null -> "Editing: ${editing?.body.orEmpty()}"
            target != null -> "Replying to ${target.senderName.ifEmpty { "yourself" }}: ${target.body}"
            else -> ""
        }
    }

    private fun scrollTo(id: String) {
        val index = shown.indexOfFirst { it.id == id }
        if (index >= 0) Motion.scrollTo(list, index)
    }

    /** An action goes to the network of the message it is on. */
    private fun sourceOf(api: EngineApi, message: Message) =
        Engine.inbox(api).source(message.chat?.network ?: key.network)

    private fun act(message: Message, call: (Source) -> Unit) {
        showError(null)
        Engine.call(this, { call(sourceOf(it, message)) }) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }

    private fun choosePicture() {
        AlertDialog.Builder(this)
            .setTitle("Picture from")
            .setItems(rowMembers.map { describe(it, labels).substringBefore('\n') }.toTypedArray()) { _, which ->
                val chat = rowMembers[which].key
                showError(null)
                Engine.call(this, { api -> api.setPersonPicture(person, chat.network, chat.id) }) { result ->
                    result.onFailure(::showError)
                    refresh()
                }
            }
            .showThemed()
    }

    private fun targetLabel(chat: Chat): String {
        val network = labels[chat.key.network] ?: networkLabel(chat.key.network)
        return if (choices.count { it.key.network == chat.key.network } > 1) "$network, ${chat.name}" else network
    }

    private var chipShown: String? = null

    private fun showTarget() {
        val chip = findViewById<TextView>(R.id.target)
        val label = choices.firstOrNull { it.key == target }?.let(::targetLabel)
        val text = label ?: "No reply"
        // The chip changing networks is the one thing here worth a movement; the first showing is not a change.
        val moved = label != null && chipShown != null && chipShown != label
        if (label != null) chipShown = label
        chip.text = text
        if (moved) ThreadMotion.chipChanged(chip, Motion.reduced(this))
        // Said as it reads, so a screen reader and voice control both get the network.
        chip.contentDescription = if (label != null) "Reply on $label" else "Reply on: no chat takes a reply"
    }

    private fun chooseTarget() {
        if (choices.size < 2) return
        AlertDialog.Builder(this)
            .setTitle("Reply on")
            .setItems(choices.map(::targetLabel).toTypedArray()) { _, which ->
                target = choices[which].key
                chosen = true
                // A reply stays only on the chat it was made on.
                if (replyTo != null && (MessageActions.replyAfterChip(replyTo?.chat, target?.network.orEmpty()) == null || replyTo?.chat != target)) {
                    replyTo = null
                    showAction()
                }
                showTarget()
                updateComposer()
            }
            .showThemed()
    }

    private fun react(message: Message, emoji: String) {
        if (MessageActions.toggle(message, emoji)) act(message) { it.unreact(message.id, emoji) } else act(message) { it.react(message.id, emoji) }
    }

    /** The long-press menu: the reactions the chat takes, then what can be done with the message. */
    private fun showMessageMenu(message: Message) {
        val items = MessageActions.items(message)
        val emoji = MessageActions.quick(message.actions)
        if (items.isEmpty() && emoji.isEmpty()) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                resources.getDimensionPixelSize(R.dimen.space_xl), resources.getDimensionPixelSize(R.dimen.space_xl),
                resources.getDimensionPixelSize(R.dimen.space_xl), resources.getDimensionPixelSize(R.dimen.space_s),
            )
        }
        val dialog = AlertDialog.Builder(this).setView(box).create()
        if (emoji.isNotEmpty()) {
            // A row that wraps: at a large font or a narrow screen the reactions go on to a second line.
            val row = FlowRow(this)
            for (e in emoji) row.addView(reactionCell(e, "React $e", "react") { dialog.dismiss(); react(message, e) })
            if (MessageActions.more(message.actions).isNotEmpty()) {
                row.addView(reactionCell("\u2026", "More reactions", null) { dialog.dismiss(); showMoreReactions(message) })
            }
            box.addView(row)
        }
        for (item in items) {
            box.addView(
                Button(this).apply {
                    text = when (item) {
                        MessageActions.Item.REPLY -> "Reply"
                        MessageActions.Item.COPY -> "Copy"
                        MessageActions.Item.EDIT -> "Edit"
                        MessageActions.Item.UNSEND -> "Unsend"
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        when (item) {
                            MessageActions.Item.REPLY -> startReply(message)
                            MessageActions.Item.COPY -> copy(message.body)
                            MessageActions.Item.EDIT -> startEdit(message)
                            MessageActions.Item.UNSEND -> confirmUnsend(message)
                        }
                    }
                },
            )
        }
        look.paintDialogContent(box)
        look.show(dialog)
    }

    /** One emoji to tap: sized by the type scale, at least a finger wide and high, and reachable with a keyboard. */
    private fun reactionCell(text: String, description: String, tag: String?, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_emoji))
        gravity = android.view.Gravity.CENTER
        minWidth = resources.getDimensionPixelSize(R.dimen.touch_min)
        minHeight = resources.getDimensionPixelSize(R.dimen.touch_min)
        contentDescription = description
        this.tag = tag
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun showMoreReactions(message: Message) {
        val all = MessageActions.more(message.actions)
        AlertDialog.Builder(this)
            .setItems(all.toTypedArray()) { _, which -> react(message, all[which]) }
            .showThemed()
    }

    private fun copy(text: String) {
        getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("message", text))
    }

    private fun startEdit(message: Message) {
        replyTo = null
        editing = message
        val input = findViewById<EditText>(R.id.text)
        input.setText(message.body)
        input.setSelection(input.text.length)
        showAction()
    }

    private fun confirmUnsend(message: Message) {
        val network = message.chat?.network ?: key.network
        val leaves = if (network == "telegram" || network == InstagramAccount.NETWORK) "It is removed for everyone." else "Everyone sees that you unsent it."
        AlertDialog.Builder(this)
            .setMessage("Unsend this message? $leaves")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unsend") { _, _ -> act(message) { it.unsend(message.id) } }
            .showThemed()
    }

    // Sending a file, a picture or a recording

    private fun updateComposer() {
        val recording = recorder.recording
        findViewById<View>(R.id.send_box).visibility = if (canSend && !recording) View.VISIBLE else View.GONE
        findViewById<View>(R.id.recording_box).visibility = if (canSend && recording) View.VISIBLE else View.GONE
    }

    /** Nothing new is started while a file is prepared or sent, or something is open. */
    private fun updateControls() {
        val free = !asking && key !in Sending
        findViewById<View>(R.id.attach).isEnabled = free
        findViewById<View>(R.id.mic).isEnabled = free
    }

    /** True once for the one who gets to send; the second of two taps in one frame finds it taken. */
    private fun claim(): Boolean {
        if (!Sending.claim(key)) return false
        updateControls()
        return true
    }

    private fun release() {
        Sending.release(key)
        if (!isDestroyed) updateControls()
    }

    private fun chooseAttachment() {
        if (asking || key in Sending) return
        AlertDialog.Builder(this)
            .setItems(arrayOf("Photo or video", "File", "Camera")) { _, which ->
                when (which) {
                    0 -> launch(gallery(), REQUEST_GALLERY)
                    1 -> launch(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                        REQUEST_FILE,
                    )
                    else -> takePicture()
                }
            }
            .showThemed()
    }

    /** Android's own pickers: no storage permission. */
    private fun gallery(): Intent =
        if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))

    private fun launch(intent: Intent, request: Int): Boolean {
        showError(null)
        asking = true
        updateControls()
        try {
            startActivityForResult(intent, request)
            return true
        } catch (e: ActivityNotFoundException) {
            asking = false
            updateControls()
            showError(IllegalStateException("No app can do this"))
            return false
        }
    }

    /** The camera app writes into a file of ours: no CAMERA permission is needed for that. */
    private fun takePicture() {
        camera?.let(Captures::drop)
        // The extension tells the provider, and so whoever reads it, that this is a picture.
        val file = Captures.create(this, ".jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.media", file)
        camera = file
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("", uri)
        if (!launch(intent, REQUEST_CAMERA)) {
            camera = null
            Captures.drop(file)
        }
    }

    private fun sendCamera(file: File) {
        if (!claim()) return Captures.drop(file)
        showError(null)
        val uri = FileProvider.getUriForFile(this, "$packageName.media", file)
        deliver(file) { limit -> prepare(applicationContext, uri, asFile = false, maxBytes = limit) }
    }

    /** Sends what the owner picked, once however often it is asked for. */
    internal fun sendUri(uri: Uri, asFile: Boolean) {
        if (!claim()) return
        showError(null)
        deliver(null) { limit -> prepare(applicationContext, uri, asFile, limit) }
    }

    /**
     * Prepares and sends in the background, then deletes every copy made, whether the send
     * worked or not. Nothing is tried again: a failure is shown and the owner decides.
     */
    private fun deliver(also: File?, prepared: (Long) -> Prepared) {
        val to = target ?: key
        Engine.call(this, { api ->
            val source = sendSource(api, to)
            var made: Prepared? = null
            try {
                val file = prepared(source.maxFileBytes).also { made = it }
                source.sendFile(to.id, file.path, file.kind, file.mime, file.name, file.width, file.height, file.durationMS)
                    .also { Engine.inbox(api).sent(to) }
            } finally {
                made?.let { Captures.drop(File(it.path)) }
                also?.let(Captures::drop)
            }
        }) { result ->
            release()
            result.onFailure(::showError)
            refresh()
        }
    }

    private fun startRecording() {
        if (recorder.recording || asking || key in Sending || !canSend) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Asked for now, at the first use: never at startup.
            asking = true
            updateControls()
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        showError(null)
        try {
            recorder.start(voice)
            recordingAs = voice
        } catch (e: IllegalStateException) {
            showError(e)
            return
        }
        updateComposer()
        main.post(tick)
    }

    private fun finishRecording() {
        if (!recorder.recording || !claim()) return
        main.removeCallbacks(tick)
        val recorded = recorder.stop()
        updateComposer()
        if (recorded == null) {
            release()
            showError(IllegalStateException("Recording too short"))
            return
        }
        showError(null)
        deliver(null) {
            Prepared(recorded.file.path, MediaKind.VOICE, recordingAs.mime, recordingAs.fileName, durationMS = recorded.durationMS)
        }
    }

    private fun discardRecording() {
        main.removeCallbacks(tick)
        if (!recorder.recording) return
        recorder.cancel()
        updateComposer()
    }

    private fun confirmDelete() {
        val leave = if (chat?.isGroup == true) " You will leave the group." else ""
        AlertDialog.Builder(this)
            .setMessage("Delete this request? $deleteNote$leave")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                showError(null)
                Engine.call(this, { source(it).deleteRequest(key.id) }) { result ->
                    result.fold({ finish() }, ::showError)
                }
            }
            .showThemed()
    }

    /** A retried message has a new ID: the pages kept in front of the newest one must not keep the old. */
    private fun dropReplaced(id: String) {
        replaced += id
        display(shown)
    }

    /** Opens a link the network's own app or site shows better than this one: nothing here fetches the page. */
    private fun openLink(link: String) {
        try {
            startLink(this, Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: android.content.ActivityNotFoundException) {
            showError(IllegalStateException("No app can open this link"))
        }
    }

    private fun display(all: List<Message>) {
        val last = shown.lastOrNull()?.id
        shown = all.filter { it.id !in replaced }
        // What came in after the newest message that was already here; the first showing and older pages are not "new".
        val at = if (last == null) -1 else shown.indexOfFirst { it.id == last }
        messages.fresh = if (at >= 0) shown.drop(at + 1).map { it.id }.toSet() else emptySet()
        shown.forEach { message -> message.chat?.let { owners[message.id] = it.network } }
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
        val incoming = shown.lastOrNull { !it.fromMe }?.id ?: return
        if (incoming == markedRead) return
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

    private val touchedFiles = HashSet<String>()

    private fun syncVisibleMedia() {
        val from = list.firstVisiblePosition.coerceIn(0, shown.size)
        val visible = shown.subList(from, (from + list.childCount).coerceAtMost(shown.size))
        media.sync(visible)
        touchSeenFiles(visible)
    }

    /** Files on screen count as used, so the cache evicts what nobody looks at first. Once per message per screen. */
    private fun touchSeenFiles(visible: List<Message>) {
        val seen = visible.filter { it.media != null && media.path(it).isNotEmpty() && touchedFiles.add(it.id) }.map { it.id }
        if (seen.isEmpty()) return
        // Best effort: a failed touch only means a file may be evicted a little early.
        Engine.call(this, { api ->
            val inbox = Engine.inbox(api)
            seen.groupBy { owners[it] ?: key.network }.forEach { (network, ids) -> inbox.source(network).touch(ids) }
        }) { }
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
        updateOlder()
        showError(null)
        showHistoryState("Loading older messages…")
        val snapshot = shown.toList()
        Engine.call(this, { api -> thread.loadOlder(Engine.inbox(api), snapshot) }) { result ->
            loadingOlder = false
            result.fold({ older ->
                atStart = older.atStartOfAll
                prepend(older.messages)
                showHistoryState(if (atStart) "Beginning of history" else null)
                updateOlder()
                // The whole shown range is merged again, so that nothing a network just loaded is left out of it.
                if (older.asked) {
                    rereadLoaded = true
                    refresh()
                }
            }, {
                showHistoryState(null)
                updateOlder()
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
        /** Starts a link's screen. Tests put a hook here, so that nothing is launched. */
        var startLink: (Context, Intent) -> Unit = { context, intent -> context.startActivity(intent) }

        private const val NETWORK = "network"
        private const val CHAT_ID = "chatID"
        private const val PERSON = "person"
        private const val NAME = "name"
        private const val CAMERA = "camera"
        private const val EDITING = "editing"
        private const val REPLYING = "replying"
        private const val TARGET_NETWORK = "targetNetwork"
        private const val TARGET_ID = "targetID"
        private const val CHOSEN = "chosen"
        /** The longest edge of the background picture as it is drawn behind the messages. */
        private const val PICTURE_EDGE = 1200
        private const val REQUEST_GALLERY = 4101
        private const val REQUEST_FILE = 4102
        private const val REQUEST_CAMERA = 4103
        private const val REQUEST_MIC = 4104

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

private class MessageAdapter(
    context: Context,
    private val media: MediaRows,
    private val open: (String) -> Unit,
    private val goTo: (String) -> Unit = {},
    private val menu: (Message) -> Unit = {},
) :
    ArrayAdapter<Message>(context, R.layout.message) {
    /** What each position says about its neighbours, in the order of the messages. */
    var rows = emptyList<MessageRow>()

    /** Whether the chat is on a network whose shared posts are links to its own site. */
    var shares = false

    /** What each network is called; the thread of a person says which network each message came on. */
    var labels = emptyMap<String, String>()

    /** The look the rows are painted on; the screen sets it before it shows anything. */
    var look: ThreadLook = ThreadLook.of(context)

    /** Messages that arrived while the screen was open: each one moves in once, when its row is first drawn. */
    var fresh = emptySet<String>()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = (convertView ?: View.inflate(context, R.layout.message, null)) as LinearLayout
        val message = getItem(position)!!
        val item = rows.getOrNull(position)?.takeIf { it.message === message } ?: MessageRow(message, false, false, null, !message.fromMe)
        view.findViewById<TextView>(R.id.network_label).apply {
            text = message.chat?.let { labels[it.network] ?: networkLabel(it.network) }.orEmpty()
            visibility = if (message.chat != null) View.VISIBLE else View.GONE
        }
        view.setOnLongClickListener { menu(message); true }
        Ui.longPressAction(view, "React, reply, copy and more") { menu(message) }
        view.findViewById<TextView>(R.id.quote).apply {
            val quote = message.replyTo.takeIf { !message.unsent }
            visibility = if (quote != null) View.VISIBLE else View.GONE
            text = quote?.let(MessageActions::quoteText).orEmpty()
            setOnClickListener { quote?.takeIf { !it.unsent && !it.missing }?.let { goTo(it.messageID) } }
        }
        view.findViewById<TextView>(R.id.reactions).apply {
            val shown = if (message.unsent) emptyList() else message.reactions
            visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
            text = MessageActions.summary(shown)
            contentDescription = shown.joinToString(", ") { r -> "${r.emoji} ${r.count}" + if (r.mine) " (yours)" else "" }
        }
        view.findViewById<TextView>(R.id.sender).apply {
            text = message.senderName
            visibility = if (item.showSender) View.VISIBLE else View.GONE
        }
        view.findViewById<TextView>(R.id.body).apply {
            text = if (message.unsent) "Message unsent" else message.body
            setTypeface(null, if (message.unsent) android.graphics.Typeface.ITALIC else android.graphics.Typeface.NORMAL)
            // A file's name is already shown with the file.
            visibility = if (!message.unsent && message.media != null && (message.body.isEmpty() || message.body == message.media.name)) View.GONE else View.VISIBLE
        }
        view.findViewById<Button>(R.id.open_in_instagram).apply {
            val link = if (shares || message.chat?.network == InstagramAccount.NETWORK) instagramLink(message.body) else null
            visibility = if (link != null) View.VISIBLE else View.GONE
            setOnClickListener { link?.let(open) }
        }
        view.findViewById<TextView>(R.id.status).apply {
            text = ThreadRows.statusLine(message)
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        media.bind(view, message)
        Bubbles.style(view, item, look, labels)
        if (message.id in fresh) {
            fresh = fresh - message.id
            ThreadMotion.arrive(view, Motion.reduced(context))
        } else {
            ThreadMotion.rest(view)
        }
        return view
    }
}
