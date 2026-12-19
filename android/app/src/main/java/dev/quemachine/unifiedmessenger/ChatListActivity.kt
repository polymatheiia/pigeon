package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatListState(
    val rows: List<PersonRow>,
    /** Each network's name. */
    val labels: Map<String, String>,
    val failures: List<String>,
    val messenger: SourceState,
    val loggedIn: Boolean,
    val noHistory: Boolean,
    /** The WhatsApp accounts that were added, and the slot that is still free, if any. */
    val whatsApp: List<WhatsAppView> = emptyList(),
    val freeSlot: String? = null,
    /** The networks beside Messenger, with why each is not connected if it is not. */
    val others: List<OtherState> = emptyList(),
    /** What the Telegram login button says, or null when it is not shown. */
    val telegramLogin: String? = null,
    /** A Telegram account is logged in, so a chat can be made on it. */
    val telegramReady: Boolean = false,
    /** Whether the Instagram account was added, and what its login button says, or null when it is not shown. */
    val instagramAdded: Boolean = false,
    val instagramLogin: String? = null,
    /** The folders in order, and the rows of the one that is chosen (null for All). */
    val folders: List<Folder> = emptyList(),
    val selectedFolder: Long = 0,
    val folderRows: List<PersonRow>? = null,
)

class OtherState(val network: String, val label: String, val state: SourceState)

/** An added WhatsApp account, and whether it is linked yet. */
class WhatsAppView(val slot: String, val label: String, val linked: Boolean)

private enum class Filter(val button: Int, val title: String, val shows: (PersonRow) -> Boolean) {
    ALL(R.id.filter_all, "Everything", { !it.request && !it.snoozed }),
    UNREAD(R.id.filter_unread, "Unread", { it.unread && !it.request && !it.snoozed }),
    SNOOZED(R.id.filter_snoozed, "Snoozed", { it.snoozed && !it.request }),
    REQUESTS(R.id.filter_requests, "Requests", { it.request }),
}

private const val FILTER = "filter"
private const val FOLDER = "folder"
private const val MORE = "more"
private const val SEARCH_PAUSE_MS = 250L

class ChatListActivity : Screen<ChatListState>() {
    private lateinit var chats: PersonRowAdapter
    private var filter = Filter.ALL
    private var all = emptyList<PersonRow>()
    private var everyone = emptyList<PersonRow>()
    private var folders = emptyList<Folder>()

    /** The folder tab that is chosen; 0 is All. Read by the load, which runs on another thread. */
    @Volatile private var folderId = 0L
    private var freeSlot: String? = null

    /** Whether the less used actions (Backup, Log, Folders, Settings) are shown. */
    private var more = false

    private fun showMore() {
        findViewById<View>(R.id.more_panel).visibility = if (more) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.more_open).apply {
            text = if (more) "Less" else "More"
            androidx.core.view.ViewCompat.setStateDescription(this, if (more) "Backup, Log, Folders and Settings are shown" else "Backup, Log, Folders and Settings are hidden")
        }
    }

    override fun onDestroy() {
        Pictures.unlisten(this)
        super.onDestroy()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.chat_list)
        // A login that was killed midway must not leave its cookies behind.
        if (Engine.pendingStep == null && Engine.pendingStepFor("instagram") == null) LoginWeb.wipe(null)

        chats = PersonRowAdapter(this).also { it.more = ::organise }
        Pictures.listen(this) { chats.notifyDataSetChanged() }
        findViewById<ListView>(R.id.chats).apply {
            emptyView = this@ChatListActivity.findViewById(R.id.empty)
            adapter = chats
            setOnItemClickListener { _, _, position, _ ->
                val row = (chats.getItem(position) as? ListItem.Row)?.row ?: return@setOnItemClickListener
                // One thread for a person with more than one chat; a single chat opens as it always did.
                startActivity(
                    if (row.members.size > 1 && !row.request) {
                        ThreadActivity.personIntent(context, row)
                    } else {
                        ThreadActivity.intent(context, row.primary.key, row.primary.name)
                    },
                )
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val row = (chats.getItem(position) as? ListItem.Row)?.row ?: return@setOnItemLongClickListener false
                organise(row)
                true
            }
        }
        setUpSearch()
        findViewById<Button>(R.id.filter_scheduled).setOnClickListener {
            startActivity(Intent(this, ScheduledActivity::class.java))
        }
        more = state?.getBoolean(MORE) ?: false
        showMore()
        filter = state?.getString(FILTER)?.let(Filter::valueOf) ?: Filter.ALL
        folderId = state?.getLong(FOLDER) ?: 0L
        for (choice in Filter.entries) {
            findViewById<Button>(choice.button).setOnClickListener {
                filter = choice
                showFiltered()
            }
        }
        findViewById<Button>(R.id.reconnect).setOnClickListener {
            showError(null)
            Engine.call(this, { Engine.inbox(it).source(network).reconnect() }) { result ->
                result.onFailure(::showError)
                if (result.isSuccess) refresh()
            }
        }
        findViewById<Button>(R.id.log_in).setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        findViewById<Button>(R.id.log_in_instagram).setOnClickListener {
            startActivity(LoginActivity.intent(this, "instagram"))
        }
        findViewById<Button>(R.id.add_instagram).setOnClickListener {
            // Once: a second tap meanwhile would open the screen twice.
            it.isEnabled = false
            Engine.call(this, { Engine.addInstagram(applicationContext) }) { result ->
                it.isEnabled = true
                result.fold({ startActivity(LoginActivity.intent(this, "instagram")) }, ::showError)
                refresh()
            }
        }
        findViewById<Button>(R.id.log_in_telegram).setOnClickListener {
            startActivity(Intent(this, TelegramLoginActivity::class.java))
        }
        findViewById<Button>(R.id.allow_background).setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
            )
        }
        findViewById<Button>(R.id.add_whatsapp).setOnClickListener {
            val slot = freeSlot ?: return@setOnClickListener
            // Once: a second tap meanwhile would find the slot added and open the same screen twice.
            it.isEnabled = false
            Engine.call(this, { Engine.addWhatsApp(applicationContext, slot) }) { result ->
                it.isEnabled = true
                result.fold({ startActivity(WhatsAppLoginActivity.intent(this, slot)) }, ::showError)
                refresh()
            }
        }
        findViewById<Button>(R.id.new_chat).setOnClickListener {
            startActivity(Intent(this, NewChatActivity::class.java))
        }
        findViewById<Button>(R.id.new_chat_telegram).setOnClickListener {
            startActivity(NewChatActivity.intent(this, "telegram"))
        }
        findViewById<Button>(R.id.suggestions).setOnClickListener {
            startActivity(Intent(this, SuggestionsActivity::class.java))
        }
        findViewById<Button>(R.id.more_open).setOnClickListener {
            more = !more
            showMore()
        }
        findViewById<Button>(R.id.backup_open).setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        findViewById<Button>(R.id.folders_open).setOnClickListener {
            startActivity(FolderEditorActivity.intent(this))
        }
        findViewById<Button>(R.id.settings_open).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.show_log).setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }

        // Once per start of the app, not again at every rotation or theme change; and the service may be refused from the background.
        if (state == null) {
            Backup.schedule(this)
            AppIcons.sync(this, AppSettings(this))
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
            }
            runCatching { startForegroundService(Intent(this, EngineService::class.java)) }
        }
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(FILTER, filter.name)
        state.putLong(FOLDER, folderId)
        state.putBoolean(MORE, more)
    }

    override fun load(api: EngineApi, halted: String): ChatListState {
        val loggedIn = api.loggedIn()
        // While a login step runs this is refused; the next refresh will ask again.
        val noHistory = halted == "" && loggedIn && !runCatching { api.historySetUp() }.getOrDefault(true)
        val inbox = Engine.inbox(api)
        val (rows, failures) = inbox.rows(api)
        val labels = inbox.sources.associate { it.network to it.label }
        val accounts = inbox.whatsAppSources().map { source ->
            WhatsAppView(source.network, source.label, runCatching { source.engine!!.loggedIn() }.getOrDefault(true))
        }
        val added = WhatsAppAccounts.added(applicationContext)
        val free = WhatsAppAccounts.slots.firstOrNull { it !in added }
        val others = inbox.sources.filter { it.network != network }.map { source ->
            OtherState(source.network, source.label, runCatching { source.state() }.getOrDefault(SourceState()))
        }
        val telegram = inbox.sources.filterIsInstance<TelegramSource>().firstOrNull()?.let { source ->
            val stopped = source.state().stopped
            when {
                source.session.auth.auth == TgAuth.READY -> null
                stopped != "" -> "Telegram stopped: $stopped. Log in again"
                else -> "Log in to Telegram"
            }
        }
        val ready = inbox.sources.filterIsInstance<TelegramSource>().any { it.session.auth.auth == TgAuth.READY }
        val instagram = inbox.sources.filterIsInstance<EngineSource>().firstOrNull { it.network == InstagramAccount.NETWORK }?.let { source ->
            val unfinished = Engine.pendingStepFor(source.network) != null
            when {
                source.state().stopped != "" -> null
                unfinished -> "Continue login to Instagram"
                !runCatching { source.api.loggedIn() }.getOrDefault(true) -> "Log in to Instagram"
                else -> null
            }
        }
        val folders = runCatching { parseFolders(api.folders()) }.getOrDefault(emptyList())
        // A folder that was deleted meanwhile is the same as All.
        val chosen = folderId.takeIf { id -> folders.any { it.id == id } } ?: 0L
        val inFolder = if (chosen == 0L) null else runCatching { inbox.folderRows(api, chosen) }.getOrNull()
        return ChatListState(
            rows, labels, failures, inbox.source(network).state(), loggedIn, noHistory, accounts, free, others,
            telegramLogin = telegram, telegramReady = ready,
            instagramAdded = InstagramAccount.added(applicationContext), instagramLogin = instagram,
            folders = folders, selectedFolder = if (inFolder == null) 0L else chosen, folderRows = inFolder,
        )
    }

    override fun show(data: ChatListState) {
        showError(data.failures.takeIf { it.isNotEmpty() }?.let { Exception(it.joinToString("\n")) })
        everyone = data.rows
        folders = data.folders
        // A folder that is gone is All. A load that began before a tab was chosen shows the old rows until the next one.
        if (folderId != 0L && folders.none { it.id == folderId }) folderId = 0L
        all = data.folderRows.takeIf { data.selectedFolder == folderId } ?: data.rows
        chats.labels = data.labels
        labels = data.labels
        showFiltered()
        findViewById<TextView>(R.id.connection).apply {
            val until = data.messenger.waitingUntilMS
            text = "Messenger connects again at ${clock(until)}."
            visibility = if (until > 0) View.VISIBLE else View.GONE
        }
        findViewById<View>(R.id.reconnect).visibility =
            if (data.messenger.reconnectable) View.VISIBLE else View.GONE
        val unfinished = Engine.pendingStep != null
        findViewById<Button>(R.id.log_in).apply {
            text = if (unfinished) "Continue login" else "Log in"
            visibility = if (halted == "" && (!data.loggedIn || unfinished)) View.VISIBLE else View.GONE
        }
        freeSlot = data.freeSlot
        showOthers(data.others)
        findViewById<Button>(R.id.add_whatsapp).visibility = if (data.freeSlot != null) View.VISIBLE else View.GONE
        findViewById<ViewGroup>(R.id.whatsapp_links).apply {
            removeAllViews()
            // An account that was added and not linked yet: the way back to its screen.
            for (account in data.whatsApp.filter { !it.linked }) {
                addView(
                    Button(context).apply {
                        Ui.filled(this, Look.of(context).palette)
                        text = "Link ${account.label}"
                        setOnClickListener { startActivity(WhatsAppLoginActivity.intent(context, account.slot)) }
                    },
                )
            }
        }
        findViewById<Button>(R.id.add_instagram).visibility = if (data.instagramAdded) View.GONE else View.VISIBLE
        findViewById<Button>(R.id.log_in_instagram).apply {
            text = data.instagramLogin ?: "Log in to Instagram"
            visibility = if (data.instagramLogin != null) View.VISIBLE else View.GONE
        }
        findViewById<Button>(R.id.log_in_telegram).apply {
            text = data.telegramLogin ?: "Log in to Telegram"
            visibility = if (data.telegramLogin != null) View.VISIBLE else View.GONE
        }
        findViewById<View>(R.id.new_chat_telegram).visibility = if (data.telegramReady) View.VISIBLE else View.GONE
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        findViewById<View>(R.id.allow_background).visibility = if (exempt) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.notice).visibility = if (data.noHistory) View.VISIBLE else View.GONE
    }

    /** A time of day as the owner's phone writes it: 12 or 24 hours, in their language. */
    private fun clock(ms: Long) = android.text.format.DateFormat.getTimeFormat(this).format(Date(ms))

    /** Why each network beside Messenger is stopped or waiting, if it is. Each has its own: one does not stop the others. */
    private fun showOthers(others: List<OtherState>) {
        findViewById<LinearLayout>(R.id.source_banners).apply {
            removeAllViews()
            for (other in others) {
                val state = other.state
                if (state.stopped != "") {
                    addView(TextView(context, null, 0, R.style.App_Banner_Danger).apply {
                        text = Halts.banner(state.stopped, other.label)
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    })
                }
                if (state.waitingUntilMS > 0) {
                    addView(TextView(context, null, 0, R.style.App_Banner).apply { text = "${other.label} connects again at ${clock(state.waitingUntilMS)}." })
                }
                if (state.reconnectable) {
                    addView(
                        Button(context).apply {
                            Ui.filled(this, Look.of(context).palette)
                            text = "Reconnect ${other.label}"
                            setOnClickListener {
                                showError(null)
                                Engine.call(context, { Engine.inbox(it).source(other.network).reconnect() }) { result ->
                                    result.onFailure { showError(it) }
                                    refresh()
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    // Pin and snooze

    /** What a long press on a row offers. Pin and snooze are the owner's, kept in this app only. */
    private fun organise(row: PersonRow) {
        val chat = row.primary
        val snoozed = row.members.any { it.snoozedUntilMS > 0 }
        val items = buildList {
            add(if (row.pinned) "Unpin" else "Pin")
            add(if (snoozed) "Change snooze" else "Snooze")
            if (snoozed) add("End snooze")
            add("Add to folder")
        }
        android.app.AlertDialog.Builder(this).setTitle(row.name.ifEmpty { chat.name }.ifEmpty { UNNAMED })
            .setItems(items.toTypedArray()) { _, which ->
                // A person's chats are put off together.
                when (items[which]) {
                    "Pin", "Unpin" -> change { inbox -> row.members.forEach { inbox.pin(it.key, !row.pinned) } }
                    "Add to folder" -> chooseFolders(row)
                    "End snooze" -> change { inbox -> row.members.forEach { inbox.unsnooze(it.key) } }
                    else -> TimePick.pick(this, "Snooze until") { at -> change { inbox -> row.members.forEach { inbox.snooze(it.key, at) } } }
                }
            }.showThemed()
    }

    /**
     * The folders as checkboxes: ticking puts the chat's person (or the group, which is a chat) in the folder, unticking
     * takes it out. Each tick is made at once. In a folder with rules, unticking keeps the person out of it.
     */
    private fun chooseFolders(row: PersonRow) {
        Engine.read(this, { api ->
            val inbox = Engine.inbox(api)
            parseFolders(api.folders()).map { it to FolderMembership.contains(inbox.folderRows(api, it.id), row) }
        }) { result ->
            result.fold({ list ->
                val title = row.name.ifEmpty { row.primary.name }.ifEmpty { UNNAMED }
                val dialog = android.app.AlertDialog.Builder(this).setTitle("Folders for $title")
                if (list.isEmpty()) {
                    dialog.setMessage("No folders yet.")
                } else {
                    dialog.setMultiChoiceItems(list.map { it.first.name }.toTypedArray(), list.map { it.second }.toBooleanArray()) { _, which, checked ->
                        val folder = list[which].first
                        val key = row.primary.key
                        showError(null)
                        Engine.call(this, { api ->
                            if (checked) api.addChatToFolder(folder.id, key.network, key.id) else api.removeChatFromFolder(folder.id, key.network, key.id)
                        }) { done ->
                            done.onFailure(::showError)
                            refresh()
                        }
                    }
                }
                dialog.setNeutralButton("Edit folders") { _, _ -> startActivity(FolderEditorActivity.intent(this)) }
                    .setPositiveButton("Done", null).showThemed()
            }, ::showError)
        }
    }

    private fun change(call: (Inbox) -> Unit) {
        showError(null)
        Engine.call(this, { api -> call(Engine.inbox(api)) }) { result ->
            result.onFailure(::showError)
            refresh()
            DueWork.run(this)
        }
    }

    // Search

    private var searchSeq = 0
    private val searchHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private lateinit var results: HitAdapter

    private fun setUpSearch() {
        results = HitAdapter(this)
        findViewById<ListView>(R.id.search_results).apply {
            adapter = results
            setOnItemClickListener { _, _, position, _ ->
                val hit = results.getItem(position)!!
                startActivity(ThreadActivity.intent(context, hit.key, hit.chatName, hit.messageID, hit.timestampMS))
            }
        }
        findViewById<android.widget.EditText>(R.id.search).addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable) = search(s.toString())
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
    }

    /** A pause after the last key; an answer that comes after a newer question is dropped. */
    private fun search(query: String) {
        val seq = ++searchSeq
        searchHandler.removeCallbacksAndMessages(null)
        val typed = query.trim()
        showSearch(typed.isNotEmpty())
        if (typed.isEmpty()) return
        searchHandler.postDelayed({
            // Not on the reading thread: a network that is slow to search must not hold up the screens and the notifier.
            Engine.call(this, { api -> Engine.inbox(api).search(typed) }) { result ->
                if (seq != searchSeq || isDestroyed) return@call
                result.fold({ (hits, failures) ->
                    results.labels = labels
                    results.setNotifyOnChange(false)
                    results.clear()
                    results.addAll(hits)
                    results.notifyDataSetChanged()
                    findViewById<TextView>(R.id.search_note).apply {
                        text = when {
                            failures.isNotEmpty() -> "Not searched: ${failures.joinToString("; ")}"
                            hits.isEmpty() -> "Nothing found"
                            else -> ""
                        }
                        visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                    }
                }, ::showError)
            }
        }, SEARCH_PAUSE_MS)
    }

    private var labels = emptyMap<String, String>()

    private fun showSearch(on: Boolean) {
        findViewById<View>(R.id.search_results).visibility = if (on) View.VISIBLE else View.GONE
        // A list that is empty while it is searched is not what the owner is looking at.
        findViewById<ListView>(R.id.chats).apply {
            visibility = if (on) View.GONE else View.VISIBLE
            // Last: it hides the list again when there is nothing to list.
            emptyView = if (on) null else this@ChatListActivity.findViewById(R.id.empty)
        }
        if (on) findViewById<View>(R.id.empty).visibility = View.GONE
        if (!on) findViewById<TextView>(R.id.search_note).apply {
            text = ""
            visibility = View.GONE
        }
    }

    private fun showFiltered() {
        val look = ListLook.of(this)
        val palette = look.palette
        findViewById<View>(android.R.id.content).setBackgroundColor(palette.surface)
        val requests = all.count { it.request }
        for (choice in Filter.entries) {
            findViewById<Button>(choice.button).apply {
                text = if (choice == Filter.REQUESTS && requests > 0) "${choice.title} ($requests)" else choice.title
                chip(this, choice == filter, palette)
            }
        }
        findViewById<Button>(R.id.filter_scheduled).let { chip(it, false, palette) }
        showFolderTabs(palette)
        chats.look = look
        results.look = look
        results.notifyDataSetChanged()
        chats.show(ChatRows.sections(all.filter(filter.shows), requests = filter == Filter.REQUESTS))
        showEmpty()
    }

    /** What an empty list says, and what to do about it: the list shows it in its place when it has no rows. */
    private fun showEmpty() {
        val folder = folders.firstOrNull { it.id == folderId }
        findViewById<TextView>(R.id.empty).text = when {
            filter == Filter.UNREAD -> "Nothing unread."
            filter == Filter.SNOOZED -> "Nothing is snoozed."
            filter == Filter.REQUESTS -> "No message requests."
            folder != null -> "Nobody is in ${folder.name}. Long-press a chat and choose Add to folder."
            else -> "No chats yet. Log in to a network above."
        }
    }

    /** A filter chip: the chosen one is filled with the accent, in bold; the others are outlined. Not colour alone. */
    private fun chip(button: Button, chosen: Boolean, palette: Palette) {
        val dp = resources.displayMetrics.density
        button.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_l)
            setColor(if (chosen) palette.accent else palette.surface)
            setStroke(Math.max(1, dp.toInt()), if (chosen) palette.accent else palette.outline)
        }
        button.setTextColor(if (chosen) palette.onAccent else palette.onSurface)
        button.typeface = if (chosen) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        button.isSelected = chosen
        androidx.core.view.ViewCompat.setStateDescription(button, if (chosen) "Selected" else null)
    }

    private fun showFolderTabs(palette: Palette) {
        val bar = findViewById<FolderTabBar>(R.id.folder_tabs)
        if (folders.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        fun counted(row: PersonRow) = row.unread && !row.request && !row.snoozed
        val allUnread = everyone.count { counted(it) && !it.muted }
        val allMuted = everyone.count { counted(it) && it.muted }
        bar.show(FolderTabs.model(folders, allUnread, allMuted), folderId, palette) { id ->
            if (id != folderId) {
                folderId = id
                refresh()
            }
        }
    }
}

internal class ChatAdapter(context: Context) : ArrayAdapter<Chat>(context, R.layout.chat_row) {
    var labels = emptyMap<String, String>()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: View.inflate(context, R.layout.chat_row, null)
        val chat = getItem(position)!!
        val weight = Typeface.defaultFromStyle(if (chat.unread) Typeface.BOLD else Typeface.NORMAL)
        view.findViewById<TextView>(R.id.name).apply {
            text = chat.name.ifEmpty { UNNAMED }
            typeface = weight
        }
        view.findViewById<TextView>(R.id.preview).apply {
            text = chat.preview
            typeface = weight
        }
        view.findViewById<TextView>(R.id.network).text = labels[chat.key.network].orEmpty() + when {
            chat.snoozed -> ", snoozed until " + SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(chat.snoozedUntilMS))
            chat.woken -> ", reminder"
            chat.pinned -> ", pinned"
            else -> ""
        }
        return view
    }
}

/** What a search found: the chat or the message, with the network it is on. */
internal class HitAdapter(context: Context) : ArrayAdapter<SearchHit>(context, R.layout.chat_row) {
    var labels = emptyMap<String, String>()
    var look: ListLook = ListLook.of(context)

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: View.inflate(context, R.layout.chat_row, null)
        val hit = getItem(position)!!
        RowPainter(context, look).paint(
            view, hit.chatName.ifEmpty { UNNAMED }, false, hit.text,
            ChatRows.time(hit.timestampMS, System.currentTimeMillis()),
            labels[hit.key.network] ?: networkLabel(hit.key.network),
            ChatRows.hitMarks(hit, labels, look.palette, look.networkColours), ChatRows.hitBadges(hit),
        )
        // A result is a chat or a message, never a picture.
        view.findViewById<View>(R.id.picture).visibility = View.GONE
        return view
    }
}
