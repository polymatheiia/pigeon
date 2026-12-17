package dev.quemachine.unifiedmessenger

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

/** chat is null once it is gone. */
/** [complete] means [messages] reaches back over everything the screen has loaded, so nothing older is kept. */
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
)

class ThreadActivity : Screen<ThreadState>() {
    private lateinit var key: ChatKey

    /** The person whose merged thread this is, 0 for the thread of one chat. */
    private var person = 0L

    /** Whose messages the thread shows, in a person's thread. */
    private var members = emptyList<ChatKey>()

    /** The chats whose networks have no older messages; filled as they say so. */
    private val atStartChats = java.util.concurrent.ConcurrentHashMap.newKeySet<ChatKey>()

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
    private lateinit var list: ListView
    internal lateinit var media: MediaRows
        private set
    private var syncPosted = false

    private var shown = emptyList<Message>()
    private val replaced = mutableSetOf<String>()
    private var loadingOlder = false
    private var atStart = false
    private var markedRead: String? = null
    private var resumed = false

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
        key = ChatKey(intent.getStringExtra(NETWORK)!!, intent.getStringExtra(CHAT_ID)!!)
        person = intent.getLongExtra(PERSON, 0)
        findViewById<TextView>(R.id.title).text = intent.getStringExtra(NAME).orEmpty().ifEmpty { UNNAMED }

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
        messages = MessageAdapter(this, media, ::openLink)
        list = findViewById(R.id.messages)
        list.adapter = messages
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
        updateControls()
        findViewById<View>(R.id.more).setOnClickListener { showMenu() }
        findViewById<View>(R.id.target).apply {
            visibility = if (person != 0L) View.VISIBLE else View.GONE
            setOnClickListener { chooseTarget() }
        }

        val input = findViewById<EditText>(R.id.text)
        // Read now: opening the thread reads the chat, which takes the notification away.
        Notifier.unsentText(this, if (person != 0L) ChatKey(PERSON_SLOT, person.toString()) else key)?.let(input::append)
        findViewById<Button>(R.id.send).setOnClickListener {
            val text = input.text.toString()
            if (text.isBlank()) return@setOnClickListener
            // Cleared at once, so that a second tap cannot send it again.
            input.text.clear()
            showError(null)
            val to = target ?: key
            Engine.call(this, { api -> sendSource(api, to).send(to.id, text) }) { result ->
                result.onFailure {
                    if (input.text.isEmpty()) input.setText(text)
                    showError(it)
                }
                // Sent, the draft is gone: the next message may move the chip again.
                if (result.isSuccess && input.text.isEmpty()) chosen = false
                refresh()
            }
        }
    }

    override val network get() = key.network

    override fun onResume() {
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
    }

    override fun onStop() {
        media.stopPlayback()
        // The microphone is not kept while the screen is away.
        discardRecording()
        super.onStop()
    }

    override fun onDestroy() {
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
        val targets = inbox.replyTargets(api, person)
        val newest = PersonThread.page(inbox, chats, 0, "", atStartChats).messages
        val labels = inbox.sources.associate { it.network to it.label }
        val voiceOf = targets.default?.let { runCatching { inbox.source(it.network).voice }.getOrNull() } ?: VoiceFormat.M4A
        val oldest = shown.firstOrNull()?.timestampMS
        var all = newest
        var complete = false
        if (rereadLoaded) {
            rereadLoaded = false
            if (oldest != null) {
                all = PersonThread.back(inbox, chats, newest, oldest, atStartChats)
                complete = true
            }
        }
        return ThreadState(row.primary, labels[row.primary.key.network].orEmpty(), all, complete, voiceOf, "", row, targets, labels)
    }

    override fun load(api: EngineApi, halted: String): ThreadState {
        if (person != 0L) return loadPerson(api)
        val source = source(api)
        val chat = source.chats().firstOrNull { it.key == key }
        val newest = source.messages(key.id, 0)
        if (!rereadLoaded) return ThreadState(chat, source.label, newest, voice = source.voice, deleteNote = source.requestDeleteNote)
        rereadLoaded = false
        // Page back until the oldest message the screen shows is covered.
        val oldest = shown.firstOrNull()?.timestampMS ?: return ThreadState(chat, source.label, newest, voice = source.voice, deleteNote = source.requestDeleteNote)
        var all = newest
        while (all.isNotEmpty() && all.first().timestampMS > oldest) {
            val page = source.messages(key.id, all.first().timestampMS, all.first().id)
            if (page.isEmpty()) break
            all = page + all
        }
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
        val request = chat?.request == true
        canSend = halted == "" && !request && (person == 0L || target != null)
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
        Engine.onScreenPerson = members.toSet()
        val targets = data.targets ?: return
        choices = targets.choices
        // A chip that was moved by hand, or has a draft behind it, stays where it is while its chat still takes replies.
        val kept = target?.takeIf { current ->
            choices.any { it.key == current } && (chosen || findViewById<EditText>(R.id.text).text.isNotEmpty())
        }
        target = kept ?: targets.default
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
            .show()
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
            .show()
    }

    private fun chooseName() {
        val names = rowMembers.map { it.name }.filter { it.isNotEmpty() }.distinct()
        AlertDialog.Builder(this)
            .setTitle("Name")
            .setItems(names.toTypedArray()) { _, which -> setName(names[which]) }
            .setNeutralButton("Typed name") { _, _ ->
                val input = EditText(this)
                AlertDialog.Builder(this)
                    .setView(input)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Save") { _, _ -> setName(input.text.toString()) }
                    .show()
            }
            .show()
    }

    private fun setName(name: String) {
        showError(null)
        Engine.call(this, { api -> api.setPersonName(person, name) }) { result ->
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
            .show()
    }

    private fun targetLabel(chat: Chat): String {
        val network = labels[chat.key.network] ?: networkLabel(chat.key.network)
        return if (choices.count { it.key.network == chat.key.network } > 1) "$network, ${chat.name}" else network
    }

    private fun showTarget() {
        findViewById<TextView>(R.id.target).text = choices.firstOrNull { it.key == target }?.let(::targetLabel) ?: "No reply"
    }

    private fun chooseTarget() {
        if (choices.size < 2) return
        AlertDialog.Builder(this)
            .setTitle("Reply on")
            .setItems(choices.map(::targetLabel).toTypedArray()) { _, which ->
                target = choices[which].key
                chosen = true
                showTarget()
                updateComposer()
            }
            .show()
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
            .show()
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
            .show()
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
        shown = all.filter { it.id !in replaced }
        shown.forEach { message -> message.chat?.let { owners[message.id] = it.network } }
        messages.setNotifyOnChange(false)
        messages.clear()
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
        val unread = if (person != 0L) members.filter { member -> rowMembers.firstOrNull { it.key == member }?.unread != false } else listOf(key)
        Engine.call(this, { api ->
            val inbox = Engine.inbox(api)
            // Every chat the thread shows is read, and each network told.
            for (chat in unread) inbox.source(chat.network).markRead(chat.id)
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
        showError(null)
        showHistoryState("Loading older messages…")
        val oldestMessage = shown.firstOrNull()
        val oldest = oldestMessage?.timestampMS ?: 0
        val oldestID = oldestMessage?.id.orEmpty()
        Engine.call(this, { api ->
            if (person != 0L) return@call loadOlderOfPerson(api, oldest, oldestID)
            val source = source(api)
            var page = if (oldest > 0) source.messages(key.id, oldest, oldestID) else emptyList()
            var end = false
            if (page.isEmpty()) {
                end = source.loadOlder(key.id)
                page = source.messages(key.id, oldest, oldestID)
            }
            page to end
        }) { result ->
            loadingOlder = false
            result.fold({ (page, end) ->
                atStart = end
                prepend(page)
                showHistoryState(if (end) "Beginning of history" else null)
                // The whole shown range is merged again, so that nothing a network just loaded is left out of it.
                if (asked.getAndSet(false)) {
                    rereadLoaded = true
                    refresh()
                }
            }, {
                showHistoryState(null)
                showError(it)
            })
        }
    }

    /**
     * Stored messages first. When the thread is held at a chat that has nothing older stored, only that chat asks
     * its network, and then the page is read again: no chat is passed over while it still has more to load.
     */
    /** A network was asked for older messages: what it gave may belong inside what is already shown. */
    private val asked = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun loadOlderOfPerson(api: EngineApi, oldest: Long, oldestID: String): Pair<List<Message>, Boolean> {
        val inbox = Engine.inbox(api)
        var page = PersonThread.page(inbox, members, oldest, oldestID, atStartChats)
        if (page.messages.isEmpty()) {
            // Everything stored is shown: ask the networks that were holding the thread, one after the other.
            for (chat in page.behind) {
                asked.set(true)
                if (inbox.source(chat.network).loadOlder(chat.id)) atStartChats.add(chat)
            }
            page = PersonThread.page(inbox, members, oldest, oldestID, atStartChats)
        }
        return page.messages to members.all { it in atStartChats }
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
        private const val REQUEST_GALLERY = 4101
        private const val REQUEST_FILE = 4102
        private const val REQUEST_CAMERA = 4103
        private const val REQUEST_MIC = 4104

        /** The thread of a person with more than one chat: their messages in one order. */
        fun personIntent(context: Context, row: PersonRow): Intent =
            intent(context, row.primary.key, row.name).putExtra(PERSON, row.personID)

        fun intent(context: Context, key: ChatKey, name: String): Intent =
            Intent(context, ThreadActivity::class.java)
                .putExtra(NETWORK, key.network).putExtra(CHAT_ID, key.id).putExtra(NAME, name)
    }
}

private class MessageAdapter(context: Context, private val media: MediaRows, private val open: (String) -> Unit) :
    ArrayAdapter<Message>(context, R.layout.message) {
    /** Whether the chat is on a network whose shared posts are links to its own site. */
    var shares = false

    /** What each network is called; the thread of a person says which network each message came on. */
    var labels = emptyMap<String, String>()


    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = (convertView ?: View.inflate(context, R.layout.message, null)) as LinearLayout
        val message = getItem(position)!!
        view.gravity = if (message.fromMe) Gravity.END else Gravity.START
        view.findViewById<TextView>(R.id.network_label).apply {
            text = message.chat?.let { labels[it.network] ?: networkLabel(it.network) }.orEmpty()
            visibility = if (message.chat != null) View.VISIBLE else View.GONE
        }
        view.findViewById<TextView>(R.id.sender).apply {
            text = message.senderName
            visibility = if (message.fromMe) View.GONE else View.VISIBLE
        }
        view.findViewById<TextView>(R.id.body).apply {
            text = message.body
            // A file's name is already shown with the file.
            visibility = if (message.media != null && (message.body.isEmpty() || message.body == message.media.name)) View.GONE else View.VISIBLE
        }
        view.findViewById<Button>(R.id.open_in_instagram).apply {
            val link = if (shares || message.chat?.network == InstagramAccount.NETWORK) instagramLink(message.body) else null
            visibility = if (link != null) View.VISIBLE else View.GONE
            setOnClickListener { link?.let(open) }
        }
        view.findViewById<TextView>(R.id.status).apply {
            text = message.status
            visibility = if (message.status == "") View.GONE else View.VISIBLE
        }
        media.bind(view, message)
        return view
    }
}
