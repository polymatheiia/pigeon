package dev.polymatheiia.pigeon

import android.os.Bundle

/** The chips above the list, each a rule for which rows it shows. */
internal enum class ChatFilter(val button: Int, val title: String, val shows: (PersonRow) -> Boolean) {
    ALL(R.id.filter_all, "Everything", { !it.request && !it.snoozed }),
    UNREAD(R.id.filter_unread, "Unread", { it.unread && !it.request && !it.snoozed }),
    SNOOZED(R.id.filter_snoozed, "Snoozed", { it.snoozed && !it.request }),
    REQUESTS(R.id.filter_requests, "Requests", { it.request }),
}

/**
 * What the chat list shows, and the choices that make it show that: the chip, the folder tab, whether the less used
 * actions are open, and the rows, folders and names of the last load. No views: the screen draws what this says, and
 * a test can say what a load and a choice make of it. [folderId] is read by the load, which runs on another thread.
 */
internal class ChatListController(state: Bundle? = null) {
    var filter = state?.getString(FILTER)?.let(ChatFilter::valueOf) ?: ChatFilter.ALL

    /** The folder tab that is chosen; 0 is All. */
    @Volatile var folderId = state?.getLong(FOLDER) ?: 0L

    /** Whether the less used actions (Backup, Log, Folders, Settings) are shown. */
    var more = state?.getBoolean(MORE) ?: false

    /** The rows of the chosen folder, or of everyone when it is All. */
    private var all = emptyList<PersonRow>()
    private var everyone = emptyList<PersonRow>()
    var folders = emptyList<Folder>()
        private set
    var labels = emptyMap<String, String>()
        private set

    fun save(state: Bundle) {
        state.putString(FILTER, filter.name)
        state.putLong(FOLDER, folderId)
        state.putBoolean(MORE, more)
    }

    fun load(data: ChatListState) {
        everyone = data.rows
        folders = data.folders
        // A folder that is gone is All. A load that began before a tab was chosen shows the old rows until the next one.
        if (folderId != 0L && folders.none { it.id == folderId }) folderId = 0L
        all = data.folderRows.takeIf { data.selectedFolder == folderId } ?: data.rows
        labels = data.labels
    }

    /** The rows under the chosen chip, with their headings. */
    fun items(): List<ListItem> = ChatRows.sections(all.filter(filter.shows), requests = filter == ChatFilter.REQUESTS)

    fun requests() = all.count { it.request }

    fun chipText(choice: ChatFilter): String = if (choice == ChatFilter.REQUESTS && requests() > 0) "${choice.title} (${requests()})" else choice.title

    /** What an empty list says, and what to do about it. */
    fun emptyText(): String {
        val folder = folders.firstOrNull { it.id == folderId }
        return when {
            filter == ChatFilter.UNREAD -> "Nothing unread."
            filter == ChatFilter.SNOOZED -> "Nothing is snoozed."
            filter == ChatFilter.REQUESTS -> "No message requests."
            folder != null -> "Nobody is in ${folder.name}. Long-press a chat and choose Add to folder."
            else -> "No chats yet. Log in to a network above."
        }
    }

    /** The folder tabs, with the counts of All over everyone, not only the chosen folder. */
    fun tabs(): List<FolderTab> {
        fun counted(row: PersonRow) = row.unread && !row.request && !row.snoozed
        return FolderTabs.model(folders, everyone.count { counted(it) && !it.muted }, everyone.count { counted(it) && it.muted })
    }

    private companion object {
        const val FILTER = "filter"
        const val FOLDER = "folder"
        const val MORE = "more"
    }
}

/**
 * Which of the screen's prompts and buttons show, and what they say, as a load, the halt and the phone say. Before the
 * first load every one of them is hidden ([HIDDEN]), and the layout starts them hidden, so that nothing flashes.
 */
internal class ChatListChrome(
    /** When Messenger connects again, or 0. */
    val messengerWaitingUntilMS: Long = 0,
    val reconnect: Boolean = false,
    val logIn: Boolean = false,
    /** What the login button says; it says "Continue login" while a step is unfinished, "Log in again" after a stop. */
    val logInText: String = "Log in",
    val addWhatsApp: Boolean = false,
    val addInstagram: Boolean = false,
    val logInInstagram: String? = null,
    val logInTelegram: String? = null,
    val allowBackground: Boolean = false,
    val notice: Boolean = false,
) {
    companion object {
        val HIDDEN = ChatListChrome()

        /** [unfinishedLogin]: a login step is waiting; [backgroundExempt]: the app may already run in the background. */
        fun of(data: ChatListState, halted: String, unfinishedLogin: Boolean, backgroundExempt: Boolean) = ChatListChrome(
            messengerWaitingUntilMS = data.messenger.waitingUntilMS,
            reconnect = data.messenger.reconnectable,
            logIn = if (halted == "") !data.loggedIn || unfinishedLogin else LoginAgain.after(halted, data.messenger.reconnectable) != LoginAgain.NO,
            logInText = if (halted != "") "Log in again" else if (unfinishedLogin) "Continue login" else "Log in",
            addWhatsApp = data.freeSlot != null,
            addInstagram = !data.instagramAdded,
            logInInstagram = data.instagramLogin,
            logInTelegram = data.telegramLogin,
            allowBackground = !backgroundExempt,
            notice = data.noHistory,
        )
    }
}
