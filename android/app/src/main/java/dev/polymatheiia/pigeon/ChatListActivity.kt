package dev.polymatheiia.pigeon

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
import java.util.Date
import java.util.Locale
import java.util.TimeZone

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
    /** Whether the Instagram account was added, and what its login button says, or null when it is not shown. */
    val instagramAdded: Boolean = false,
    val instagramLogin: String? = null,
    /** The folders in order, and the rows of the one that is chosen (null for All). */
    val folders: List<Folder> = emptyList(),
    val selectedFolder: Long = 0,
    val folderRows: List<PersonRow>? = null,
)

class OtherState(val network: String, val label: String, val state: SourceState)

/** An added WhatsApp account, whether it is linked yet, and whether linking it again ends its stop. */
class WhatsAppView(val slot: String, val label: String, val linked: Boolean, val again: Boolean = false)

class ChatListActivity : Screen<ChatListState>() {
    private lateinit var chats: PersonRowAdapter
    private lateinit var model: ChatListController
    private lateinit var search: ChatListSearch
    private lateinit var actions: ChatListActions
    private var freeSlot: String? = null

    /** Back closes the open menu first (API 33 and up; below, [onBackPressed]). */
    private val closeMenu = android.window.OnBackInvokedCallback { setMore(false) }
    private var backRegistered = false

    private fun setMore(open: Boolean) {
        model.more = open
        showMore()
    }

    private fun showMore() {
        val open = model.more
        findViewById<View>(R.id.more_panel).visibility = if (open) View.VISIBLE else View.GONE
        findViewById<View>(R.id.more_scrim).visibility = if (open) View.VISIBLE else View.GONE
        findViewById<View>(R.id.more_open).apply {
            androidx.core.view.ViewCompat.setStateDescription(this, if (open) getString(R.string.folders_backup_log_folders_and_settings) else getString(R.string.folders_backup_log_folders_and_settings2))
        }
        if (Build.VERSION.SDK_INT >= 33 && open != backRegistered) {
            if (open) onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, closeMenu)
            else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(closeMenu)
            backRegistered = open
        }
        if (open) findViewById<View>(R.id.more_panel).let { panel ->
            (0 until (panel as ViewGroup).childCount).map(panel::getChildAt).firstOrNull { it.visibility == View.VISIBLE }?.requestFocus()
        }
    }

    @Deprecated("Below API 33 only; above, the OnBackInvokedCallback closes the menu.")
    override fun onBackPressed() {
        if (model.more) setMore(false) else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** A menu line that closes the menu before it does what it says. */
    private fun menuItem(id: Int, action: (View) -> Unit) {
        findViewById<View>(id).setOnClickListener { view ->
            setMore(false)
            action(view)
        }
    }

    override fun onDestroy() {
        Pictures.unlisten(this)
        super.onDestroy()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.chat_list)
        model = ChatListController(state)
        actions = ChatListActions(this, ::showError, ::refresh)
        search = ChatListSearch(this, ::showError)
        // A login that was killed midway must not leave its cookies behind.
        if (LoginProgress.pendingStep == null && LoginProgress.pendingStepFor("instagram") == null) LoginWeb.wipe(null)

        chats = PersonRowAdapter(this).also { it.more = actions::organise }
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
                hintSeen()
                actions.organise(row)
                true
            }
        }
        findViewById<View>(R.id.row_hint).setOnClickListener { hintSeen() }
        search.bind()
        findViewById<Button>(R.id.filter_scheduled).setOnClickListener {
            startActivity(Intent(this, ScheduledActivity::class.java))
        }
        showMore()
        for (choice in ChatFilter.entries) {
            findViewById<Button>(choice.button).setOnClickListener {
                model.filter = choice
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
        menuItem(R.id.add_instagram) {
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
        menuItem(R.id.add_whatsapp) {
            val slot = freeSlot ?: return@menuItem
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
        menuItem(R.id.suggestions) {
            startActivity(Intent(this, SuggestionsActivity::class.java))
        }
        findViewById<View>(R.id.more_open).setOnClickListener { setMore(!model.more) }
        findViewById<View>(R.id.more_scrim).setOnClickListener { setMore(false) }
        menuItem(R.id.backup_open) {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        menuItem(R.id.folders_open) {
            startActivity(FolderEditorActivity.intent(this))
        }
        menuItem(R.id.settings_open) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        menuItem(R.id.show_log) {
            startActivity(Intent(this, LogActivity::class.java))
        }

        // Once per start of the app, not again at every rotation or theme change; and the service may be refused from the background.
        if (state == null) {
            Backup.schedule(this)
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
        model.save(state)
    }

    override fun load(inbox: Inbox, halted: String): ChatListState {
        val own = Engine.engineOf(inbox, network)
        val loggedIn = own.loggedIn()
        // While a login step runs this is refused; the next refresh will ask again.
        val noHistory = halted == "" && loggedIn && !runCatching { own.historySetUp() }.getOrDefault(true)
        val (rows, failures) = inbox.rows()
        val labels = inbox.sources.associate { it.network to it.label }
        val accounts = inbox.whatsAppSources().map { source ->
            val again = runCatching { source.state().let { LoginAgain.after(it.stopped, it.reconnectable) != LoginAgain.NO } }.getOrDefault(false)
            WhatsAppView(source.network, source.label, runCatching { source.engine!!.loggedIn() }.getOrDefault(true), again)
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
                stopped != "" -> "Telegram stopped. Log in again"
                else -> getString(R.string.tg_title)
            }
        }
        val instagram = inbox.sources.filterIsInstance<EngineSource>().firstOrNull { it.network == InstagramAccount.NETWORK }?.let { source ->
            val unfinished = LoginProgress.pendingStepFor(source.network) != null
            val state = source.state()
            when {
                state.stopped != "" -> getString(R.string.log_in_instagram_again).takeIf { LoginAgain.after(state.stopped, state.reconnectable) != LoginAgain.NO }
                unfinished -> getString(R.string.folders_continue_login_to_instagram)
                !runCatching { source.api.loggedIn() }.getOrDefault(true) -> getString(R.string.log_in_instagram)
                else -> null
            }
        }
        val folders = runCatching { inbox.folders() }.getOrDefault(emptyList())
        // A folder that was deleted meanwhile is the same as All.
        val chosen = model.folderId.takeIf { id -> folders.any { it.id == id } } ?: 0L
        val inFolder = if (chosen == 0L) null else runCatching { inbox.folderRows(chosen) }.getOrNull()
        return ChatListState(
            rows, labels, failures, inbox.source(network).state(), loggedIn, noHistory, accounts, free, others,
            telegramLogin = telegram,
            instagramAdded = InstagramAccount.added(applicationContext), instagramLogin = instagram,
            folders = folders, selectedFolder = if (inFolder == null) 0L else chosen, folderRows = inFolder,
        )
    }

    override fun show(data: ChatListState) {
        showError(data.failures.takeIf { it.isNotEmpty() }?.let { Exception(it.joinToString("\n")) })
        model.load(data)
        chats.labels = data.labels
        search.labels = data.labels
        showFiltered()
        val chrome = ChatListChrome.of(data, halted, LoginProgress.pendingStep != null, getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
        showChrome(chrome)
        freeSlot = data.freeSlot
        showOthers(data.others)
        findViewById<ViewGroup>(R.id.whatsapp_links).apply {
            removeAllViews()
            // An account that was added and not linked yet, or that WhatsApp unlinked: the way back to its screen.
            for (account in data.whatsApp.filter { !it.linked || it.again }) {
                addView(
                    Look.of(context).button(Look.Kind.TONAL).apply {
                        text = getString(if (account.linked) R.string.link_whatsapp_again else R.string.link_whatsapp, account.label)
                        setOnClickListener { startActivity(WhatsAppLoginActivity.intent(context, account.slot)) }
                    },
                )
            }
        }
    }

    /** The prompts and buttons of the header, as [ChatListChrome] says they are. */
    private fun showChrome(chrome: ChatListChrome) {
        fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        findViewById<TextView>(R.id.connection).text = "Messenger connects again at ${clock(chrome.messengerWaitingUntilMS)}."
        show(R.id.connection, chrome.messengerWaitingUntilMS > 0)
        show(R.id.reconnect, chrome.reconnect)
        findViewById<Button>(R.id.log_in).text = chrome.logInText
        show(R.id.log_in, chrome.logIn)
        show(R.id.add_whatsapp, chrome.addWhatsApp)
        show(R.id.add_instagram, chrome.addInstagram)
        findViewById<Button>(R.id.log_in_instagram).text = chrome.logInInstagram ?: getString(R.string.log_in_instagram)
        show(R.id.log_in_instagram, chrome.logInInstagram != null)
        findViewById<Button>(R.id.log_in_telegram).text = chrome.logInTelegram ?: getString(R.string.tg_title)
        show(R.id.log_in_telegram, chrome.logInTelegram != null)
        show(R.id.allow_background, chrome.allowBackground)
        show(R.id.notice, chrome.notice)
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
                        Look.of(context).button().apply {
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

    private fun showFiltered() {
        val look = ListLook.of(this)
        val palette = look.palette
        findViewById<View>(android.R.id.content).setBackgroundColor(palette.surface)
        for (choice in ChatFilter.entries) {
            findViewById<Button>(choice.button).apply {
                text = model.chipText(choice)
                chip(this, choice == model.filter, palette)
            }
        }
        findViewById<Button>(R.id.filter_scheduled).let { chip(it, false, palette) }
        paintChrome(palette)
        showFolderTabs(palette)
        chats.look = look
        search.paint(look)
        chats.show(model.items())
        findViewById<TextView>(R.id.empty).text = model.emptyText()
        showHint()
    }

    /** The line about the press and hold, on the first run and while there is a chat to press on. */
    private fun showHint() {
        val hint = findViewById<View>(R.id.row_hint)
        hint.visibility = if (!Hints(this).seen(Hints.LONG_PRESS) && model.items().any { it is ListItem.Row }) View.VISIBLE else View.GONE
    }

    private fun hintSeen() {
        Hints(this).markSeen(Hints.LONG_PRESS)
        findViewById<View>(R.id.row_hint).visibility = View.GONE
    }

    /**
     * The title bar, the menu, the search field and New chat, on the palette: the one filled action is New chat; the
     * menu is a raised card; the search field a filled pill with its icon.
     */
    private fun paintChrome(palette: Palette) {
        val dp = resources.displayMetrics.density
        findViewById<TextView>(R.id.list_title).setTextColor(palette.onSurface)
        findViewById<android.widget.ImageButton>(R.id.more_open).apply {
            imageTintList = android.content.res.ColorStateList.valueOf(palette.onSurface)
            background = Ui.ripple(null, palette)
        }
        findViewById<android.widget.EditText>(R.id.search).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 24 * dp
                setColor(palette.surfaceContainerHigh)
            }
            setTextColor(palette.onSurface)
            setHintTextColor(palette.muted)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(palette.muted)
        }
        findViewById<Button>(R.id.new_chat).apply {
            background = Ui.ripple(android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 28 * dp
                setColor(palette.accent)
            }, palette.copy(accent = palette.onAccent))
            setTextColor(palette.onAccent)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(palette.onAccent)
        }
        val panel = findViewById<LinearLayout>(R.id.more_panel)
        panel.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_m)
            setColor(palette.surfaceContainerHigh)
        }
        for (i in 0 until panel.childCount) {
            (panel.getChildAt(i) as? Button)?.apply {
                background = Ui.ripple(null, palette)
                setTextColor(palette.onSurface)
            }
        }
    }

    /**
     * A filter chip, 32 dp to the eye in a 48 dp target: the chosen one is filled with the accent's container, in
     * bold; the others are outlined. Not colour alone.
     */
    private fun chip(button: Button, chosen: Boolean, palette: Palette) {
        val dp = resources.displayMetrics.density
        val inset = (8 * dp).toInt()
        // A background with padding of its own (the inset) replaces the view's: keep the style's padding.
        val (left, top, right, bottom) = listOf(button.paddingStart, button.paddingTop, button.paddingEnd, button.paddingBottom)
        button.background = Ui.ripple(android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_s)
            setColor(if (chosen) palette.accentContainer else palette.surface)
            setStroke(Math.max(1, dp.toInt()), if (chosen) palette.accentContainer else palette.outline)
        }, 0, inset, 0, inset), palette)
        button.setPaddingRelative(left, top, right, bottom)
        button.setTextColor(if (chosen) palette.onAccentContainer else palette.onSurface)
        button.typeface = if (chosen) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        button.isSelected = chosen
        androidx.core.view.ViewCompat.setStateDescription(button, if (chosen) getString(R.string.folders_selected) else null)
    }

    private fun showFolderTabs(palette: Palette) {
        val bar = findViewById<FolderTabBar>(R.id.folder_tabs)
        if (model.folders.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        bar.show(model.tabs(), model.folderId, palette) { id ->
            if (id != model.folderId) {
                model.folderId = id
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
            chat.snoozed -> ", snoozed until " + Times.weekdayClock(chat.snoozedUntilMS, TimeZone.getDefault(), Locale.getDefault(), Times.hour24(context))
            chat.woken -> ", reminder"
            chat.pinned -> ", pinned"
            else -> ""
        }
        view.findViewById<android.widget.ImageView>(R.id.picture).let {
            it.clipToCircle()
            it.visibility = View.VISIBLE
            Pictures.show(context, it, chat.key, InitialDrawable(initialOf(chat.name), Look.of(context).palette))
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
            ChatRows.time(hit.timestampMS, System.currentTimeMillis(), hour24 = Times.hour24(context)),
            labels[hit.key.network] ?: networkLabel(hit.key.network),
            ChatRows.hitMarks(hit, labels, look.palette, look.networkColours), ChatRows.hitBadges(hit),
        )
        // A result is a chat or a message, never a picture.
        view.findViewById<View>(R.id.picture).visibility = View.GONE
        return view
    }
}
