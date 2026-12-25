package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.util.Locale
import java.util.TimeZone

class ChatListState(
    val rows: List<PersonRow>,
    /** Each network's name. */
    val labels: Map<String, String>,
    val failures: List<String>,
    /** Each network, for the line that says which want the owner. */
    val networks: List<NetworkItem> = emptyList(),
    /** The folders in order, and the rows of the one that is chosen (null for All). */
    val folders: List<Folder> = emptyList(),
    val selectedFolder: Long = 0,
    val folderRows: List<PersonRow>? = null,
)

class ChatListActivity : Screen<ChatListState>() {
    private lateinit var chats: PersonRowAdapter
    private lateinit var model: ChatListController
    private lateinit var search: ChatListSearch
    private lateinit var actions: ChatListActions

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
        if (!LoginProgress.anyPendingStep && !LoginActivity.webOpen) LoginWeb.wipe(null)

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
        for (choice in ChatFilter.entries) {
            findViewById<Button>(choice.button).setOnClickListener {
                model.filter = choice
                showFiltered()
            }
        }
        findViewById<Button>(R.id.new_chat).setOnClickListener {
            startActivity(Intent(this, NewChatActivity::class.java))
        }
        findViewById<View>(R.id.settings_open).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        // What the line says is about accounts, so it leads to them.
        findViewById<View>(R.id.networks_line).setOnClickListener { startActivity(Intent(this, AccountsActivity::class.java)) }
        findViewById<View>(R.id.settings_open).tooltipText = getString(R.string.settings_open)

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
        val (rows, failures) = inbox.rows()
        val labels = inbox.sources.associate { it.network to it.label }
        val folders = runCatching { inbox.folders() }.getOrDefault(emptyList())
        // A folder that was deleted meanwhile is the same as All.
        val chosen = model.folderId.takeIf { id -> folders.any { it.id == id } } ?: 0L
        val inFolder = if (chosen == 0L) null else runCatching { inbox.folderRows(chosen) }.getOrNull()
        return ChatListState(
            rows, labels, failures, networkItems(applicationContext, inbox),
            folders = folders, selectedFolder = if (inFolder == null) 0L else chosen, folderRows = inFolder,
        )
    }

    override fun show(data: ChatListState) {
        showError(data.failures.takeIf { it.isNotEmpty() }?.let { Exception(it.joinToString("\n")) })
        model.load(data)
        chats.labels = data.labels
        search.labels = data.labels
        showFiltered()
        val line = networksLine(this, data.networks)
        findViewById<TextView>(R.id.networks_line).apply {
            text = line.orEmpty()
            visibility = if (line == null) View.GONE else View.VISIBLE
            val danger = data.networks.any { it.state.stopped != "" || !it.opened }
            setBackgroundColor(context.getColor(if (danger) R.color.danger_container else R.color.surface_container_high))
            setTextColor(if (danger) context.getColor(R.color.on_danger_container) else ListLook.of(context).palette.onSurface)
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
     * The search field, the settings button and New chat, on the palette: the one filled action is New chat; the search
     * field is a filled pill with its icon.
     */
    private fun paintChrome(palette: Palette) {
        val dp = resources.displayMetrics.density
        findViewById<android.widget.ImageButton>(R.id.settings_open).apply {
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
