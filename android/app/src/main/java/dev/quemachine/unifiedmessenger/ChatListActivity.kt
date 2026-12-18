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
)

class OtherState(val network: String, val label: String, val state: SourceState)

/** An added WhatsApp account, and whether it is linked yet. */
class WhatsAppView(val slot: String, val label: String, val linked: Boolean)

private enum class Filter(val button: Int, val title: String, val shows: (PersonRow) -> Boolean) {
    ALL(R.id.filter_all, "All", { !it.request }),
    UNREAD(R.id.filter_unread, "Unread", { it.unread && !it.request }),
    REQUESTS(R.id.filter_requests, "Requests", { it.request }),
}

private const val FILTER = "filter"

class ChatListActivity : Screen<ChatListState>() {
    private lateinit var chats: PersonRowAdapter
    private var filter = Filter.ALL
    private var all = emptyList<PersonRow>()
    private var freeSlot: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.chat_list)
        // A login that was killed midway must not leave its cookies behind.
        if (Engine.pendingStep == null && Engine.pendingStepFor("instagram") == null) LoginWeb.wipe(null)

        chats = PersonRowAdapter(this)
        Pictures.onLoaded = { chats.notifyDataSetChanged() }
        findViewById<ListView>(R.id.chats).apply {
            adapter = chats
            setOnItemClickListener { _, _, position, _ ->
                val row = chats.getItem(position)!!
                // One thread for a person with more than one chat; a single chat opens as it always did.
                startActivity(
                    if (row.members.size > 1 && !row.request) {
                        ThreadActivity.personIntent(context, row)
                    } else {
                        ThreadActivity.intent(context, row.primary.key, row.primary.name)
                    },
                )
            }
        }
        filter = state?.getString(FILTER)?.let(Filter::valueOf) ?: Filter.ALL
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
        findViewById<Button>(R.id.backup_open).setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        Backup.schedule(this)
        findViewById<Button>(R.id.show_log).setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        startForegroundService(Intent(this, EngineService::class.java))
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(FILTER, filter.name)
    }

    override fun load(api: EngineApi, halted: String): ChatListState {
        val loggedIn = api.loggedIn()
        // While a login step runs this is refused; the next refresh will ask again.
        val noHistory = halted == "" && loggedIn && !runCatching { api.historySetUp() }.getOrDefault(true)
        val inbox = Engine.inbox(api)
        val (rows, failures) = inbox.rows(api)
        val labels = inbox.sources.associate { it.network to it.label }
        val accounts = inbox.sources.filterIsInstance<WhatsAppSource>().map { source ->
            WhatsAppView(source.slot, source.label, runCatching { source.api.loggedIn() }.getOrDefault(true))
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
        val instagram = inbox.sources.filterIsInstance<InstagramSource>().firstOrNull()?.let { source ->
            val unfinished = Engine.pendingStepFor(source.network) != null
            when {
                source.state().stopped != "" -> null
                unfinished -> "Continue login to Instagram"
                !runCatching { source.api.loggedIn() }.getOrDefault(true) -> "Log in to Instagram"
                else -> null
            }
        }
        return ChatListState(
            rows, labels, failures, inbox.source(network).state(), loggedIn, noHistory, accounts, free, others,
            telegramLogin = telegram, telegramReady = ready,
            instagramAdded = InstagramAccount.added(applicationContext), instagramLogin = instagram,
        )
    }

    override fun show(data: ChatListState) {
        showError(data.failures.takeIf { it.isNotEmpty() }?.let { Exception(it.joinToString("\n")) })
        all = data.rows
        chats.labels = data.labels
        showFiltered()
        findViewById<TextView>(R.id.connection).apply {
            val until = data.messenger.waitingUntilMS
            val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(until))
            text = "Messenger connects again at $time. It connected 3 times in the last hour."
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
        findViewById<LinearLayout>(R.id.whatsapp_links).apply {
            removeAllViews()
            // An account that was added and not linked yet: the way back to its screen.
            for (account in data.whatsApp.filter { !it.linked }) {
                addView(
                    Button(context).apply {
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

    /** Why each network beside Messenger is stopped or waiting, if it is. Each has its own: one does not stop the others. */
    private fun showOthers(others: List<OtherState>) {
        findViewById<LinearLayout>(R.id.source_banners).apply {
            removeAllViews()
            for (other in others) {
                val state = other.state
                if (state.stopped != "") {
                    addView(TextView(context).apply { text = "Stopped: ${state.stopped}. Nothing more is sent to ${other.label}." })
                }
                if (state.waitingUntilMS > 0) {
                    val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(state.waitingUntilMS))
                    addView(TextView(context).apply { text = "${other.label} connects again at $time." })
                }
                if (state.reconnectable) {
                    addView(
                        Button(context).apply {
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
        for (choice in Filter.entries) {
            findViewById<Button>(choice.button).apply {
                val requests = all.count { it.request }
                text = if (choice == Filter.REQUESTS && requests > 0) "${choice.title} ($requests)" else choice.title
                isSelected = choice == filter
                alpha = if (choice == filter) 1f else 0.5f
            }
        }
        chats.clear()
        chats.addAll(all.filter(filter.shows))
    }
}

internal class PersonRowAdapter(context: Context) : ArrayAdapter<PersonRow>(context, R.layout.chat_row) {
    var labels = emptyMap<String, String>()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: View.inflate(context, R.layout.chat_row, null)
        val row = getItem(position)!!
        val weight = Typeface.defaultFromStyle(if (row.unread) Typeface.BOLD else Typeface.NORMAL)
        view.findViewById<TextView>(R.id.name).apply {
            text = row.name.ifEmpty { UNNAMED }
            typeface = weight
        }
        view.findViewById<TextView>(R.id.preview).apply {
            text = row.preview
            typeface = weight
        }
        // The networks the person is on, each once, in the order of their chats.
        view.findViewById<TextView>(R.id.network).text =
            row.shown.map { labels[it.key.network] ?: networkLabel(it.key.network) }.distinct().joinToString(", ")
        Pictures.show(context, view.findViewById(R.id.picture), row.picture)
        return view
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
        view.findViewById<TextView>(R.id.network).text = labels[chat.key.network]
        return view
    }
}
