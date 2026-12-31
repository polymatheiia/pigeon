package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject

/** What a failed createGroup's message starts with when the group may be on the network already. */
const val GROUP_MAYBE_CREATED = "group-maybe-created:"

/** True after a createGroup that may have made the group: asking again could make a second one. */
fun Throwable.groupMaybeCreated() = message?.startsWith(GROUP_MAYBE_CREATED) == true

/** Why a network is not connected, if it is not. */
data class SourceState(val stopped: String = "", val reconnectable: Boolean = false, val waitingUntilMS: Long = 0)

/** Something changed. It never carries message text. */
data class SourceEvent(
    val type: String,
    val key: ChatKey,
    val messageID: String = "",
    val notify: Boolean = false,
    val status: String = "",
    /** In a "reaction" event: the emoji and who reacted. */
    val emoji: String = "",
    val name: String = "",
    /** In a "call" event: the call is a video call. */
    val video: Boolean = false,
)

/** A file that is fetched only with the owner's yes. The message is the question put to them. */
class NeedsApproval(question: String) : Exception(question)

/** An engine's listener: what it says is read once, here. A payload that is not an event is dropped. */
fun engineListener(emit: (SourceEvent) -> Unit): (String) -> Unit = { payload ->
    runCatching { parseEvent(payload) }.getOrNull()?.let(emit)
}

/** The Go engine names no network: its events are Messenger's. */
fun parseEvent(json: String): SourceEvent = JSONObject(json).let {
    SourceEvent(
        it.getString("type"),
        ChatKey(it.optString("network").ifEmpty { Accounts.HOME }, it.optString("chatID")),
        it.optString("messageID"),
        it.optBoolean("notify"),
        it.optString("status"),
        it.optString("emoji"),
        it.optString("name"),
        it.optBoolean("video"),
    )
}

/** What a source can do about a call that rings: decline it. Nothing answers a call here. */
interface CallControl {
    /** Tells the network that the call [callID] is declined. Throws with the reason if it could not be. */
    fun decline(callID: String, video: Boolean)
}

/** What a voice message is recorded as, and sent under, in a network's chats. */
enum class VoiceFormat(val mime: String, val fileName: String) {
    M4A("audio/mp4", "voice.m4a"),
    OGG_OPUS("audio/ogg; codecs=opus", "voice.ogg"),
}

/** One network, as the screens use it. Calls block; none belongs on the main thread. */
interface Source {
    /** The owner's yes to the question a fetch of this message's file threw as [NeedsApproval]. */
    fun approve(messageID: String) {}

    val network: String
    val label: String

    /** The engine behind this network, for what only an engine does (linking, backup); null for a source that has none. */
    val engine: EngineNetwork? get() = null

    /** There is a login. True where it cannot be told. */
    fun loggedIn(): Boolean = true

    /** What this network lets the app do about a call that rings; null for a network whose calls are not seen here. */
    val calls: CallControl? get() = null

    /** The one voice format its chats take without conversion. */
    val voice: VoiceFormat get() = VoiceFormat.M4A
    fun chats(): List<Chat>

    /**
     * A page of stored messages before the one with time beforeMS and ID beforeID, oldest first. Zero means the
     * newest page. Messages the network stamped alike are told apart by ID, so none is skipped between pages.
     */
    fun messages(chatID: String, beforeMS: Long, beforeID: String = ""): List<Message>

    /** How a message that [send] just gave the ID of has fared: see [Message.status]. Null when it is not found. */
    fun sentStatus(chatID: String, messageID: String): String? = messages(chatID, 0).firstOrNull { it.id == messageID }?.status

    /** The message a notification is about, among the newest, or null. */
    fun arrived(chatID: String, messageID: String): Message? = messages(chatID, 0).firstOrNull { it.id == messageID }

    /** The owner started or stopped typing in the chat; a network that does not tell others does nothing. */
    fun typing(chatID: String, on: Boolean) {}

    /** The owner takes the new identity that the notice [messageID] speaks of; for networks that ask. */
    fun acceptIdentity(messageID: String) {}

    /** True means there is nothing older. */
    fun loadOlder(chatID: String): Boolean

    /** Whether it is already known, without asking the network, that [loadOlder] has nothing to bring. False when it is not known. */
    fun nothingOlder(chatID: String): Boolean = false

    /** Returns the sent message's ID. */
    fun send(chatID: String, text: String): String

    /**
     * Message actions. Each returns once the network answered, and throws with the reason if it did not: nothing has
     * changed then. [reply] returns the new message's ID, as [send] does. What the network allows on a message is in
     * [Message.actions]; a network that cannot do one of these refuses it.
     */
    fun react(messageID: String, emoji: String): Unit = throw UnsupportedOperationException("Reactions are not supported here")
    fun unreact(messageID: String, emoji: String): Unit = throw UnsupportedOperationException("Reactions are not supported here")
    fun reply(messageID: String, text: String): String = throw UnsupportedOperationException("Replies are not supported here")
    fun edit(messageID: String, text: String): Unit = throw UnsupportedOperationException("Editing is not supported here")
    fun unsend(messageID: String): Unit = throw UnsupportedOperationException("Unsending is not supported here")

    /** Removes a message, or a chat with all of it, from where it is kept. Only a network whose chats are on the phone does. */
    fun deleteMessage(messageID: String): Unit = throw UnsupportedOperationException("Deleting is not supported here")
    fun deleteChat(chatID: String): Unit = throw UnsupportedOperationException("Deleting is not supported here")

    /**
     * Sends the file at path once and returns the sent message's ID. It returns once the
     * engine has copied the file and queued the message, which is pending: the upload
     * runs after that, and the message's status says how it ended. The copy takes
     * time, so the caller runs it off the main thread. width and height are the
     * picture's and durationMS the recording's, 0 where unknown.
     */
    fun sendFile(
        chatID: String,
        path: String,
        kind: MediaKind,
        mime: String,
        name: String,
        width: Int = 0,
        height: Int = 0,
        durationMS: Long = 0,
    ): String

    /** Sends a failed message again and returns the new one's ID. */
    fun retry(messageID: String): String

    /** The path of the message's file. Downloads it unless it is cached, reporting progress events as it goes. */
    fun fetch(messageID: String): String

    /** Stops the download of the message's file. The fetch calls for it fail. */
    fun cancel(messageID: String)

    /** Notes that these messages' cached files were just seen, so the cache keeps them longer. Local: no request. */
    fun touch(messageIDs: List<String>)
    fun search(query: String): List<Person>

    /** Returns the chat's ID. */
    fun startChat(personID: String): String

    /** Returns the chat's ID. A failure for which [groupMaybeCreated] is true may have made the group. */
    fun createGroup(name: String, personIDs: List<String>): String

    /** What a group here is not, said before it is made. */
    val groupNotice: String

    /** What deleting a request does, said before it is deleted. */
    val requestDeleteNote: String get() = "It is deleted on $label too."

    /** The largest file a chat here takes, as far as this network goes. The engine may allow less in some chats. */
    val maxFileBytes: Long
    fun markRead(chatID: String)

    /** The path of the picture of the person in a one-to-one chat, "" when there is none. Local unless asked for the first time. */
    fun profilePicture(chatID: String): String = ""
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)
    fun state(): SourceState

    /** Whether a chat can be started here now: the network is logged in and not stopped. Local: no request. */
    fun canStartChat(): Boolean = state().stopped == ""
    fun reconnect()

    /** Starts the network again after a stop about the account: the owner said that the account was checked. */
    fun startAgain(): Unit = throw UnsupportedOperationException("this network is not started again from here")

    /** Stops what the source runs in the background. */
    fun close() {}

    /** True while a screen of the app is shown, false once none is: for a network that shows the owner as online. */
    fun foreground(on: Boolean) {}

    /** What this network can search; null when it cannot. */
    val searches: Searchable? get() = null

    /** What this network does with scheduled messages; null when it takes none. */
    val schedules: Schedulable? get() = null
}

/** Searching what a network holds. Telegram asks its servers too; an engine searches its store. */
interface Searchable {
    /** Chats by name and messages by text, caption or file name, newest first. Requests are not searched. */
    fun searchMessages(query: String): List<SearchHit>
}

/** A network that sends a message at a time the owner chose. */
interface Schedulable {
    /** Writes a message now to be sent to the chat at atMS. */
    fun schedule(chatID: String, text: String, atMS: Long): ScheduledMessage

    /** The scheduled messages of this network, soonest first. */
    fun scheduled(): List<ScheduledMessage>
    fun editScheduled(id: String, text: String)
    fun moveScheduled(id: String, atMS: Long)
    fun cancelScheduled(id: String)

    /** Sends it now and returns the sent message's ID. */
    fun sendScheduledNow(id: String): String

    /** Sends what is due. Called by the app's timer; a network that holds its own scheduled messages does nothing. */
    fun runDue()

    /** Messages that wait for the owner and that the owner was not told about. */
    fun scheduledNotices(): List<ScheduledMessage>
    fun scheduledNoticed(id: String)

    /** When this network's next snooze or scheduled message is due, in unix milliseconds, or 0. */
    fun nextDueMS(): Long
}

/** The scheduling of a source, or an error that says it has none. */
fun Source.scheduler(): Schedulable = schedules ?: throw UnsupportedOperationException("$label cannot schedule")

/**
 * All networks as one list. [registry] is the engine that keeps what the owner pinned and snoozed, for every
 * network: Messenger's. Without it nothing is pinned or snoozed.
 */
class Inbox(
    val sources: List<Source>,
    internal val registry: EngineRegistry? = null,
    private val snapshot: Snapshot = Snapshot.NONE,
    private val folderBook: EngineFolders? = registry as? EngineFolders,
) {
    fun source(network: String): Source =
        sources.firstOrNull { it.network == network } ?: throw NoSuchElementException(
            // The SMS network goes with the role: a thread still open says that, as SmsSend would.
            if (network == NetworkKind.SMS.id) "Pigeon is not the phone's SMS app, so it cannot send texts."
            else "No account for the network \"$network\"."
        )

    /** A network's chats, from the snapshot. Throws what the network throws. */
    fun chatsOf(network: String): List<Chat> = read(source(network), null)

    /** What is pinned and snoozed. A registry that fails leaves the list as it is, undecorated. */
    fun organise(): OrganiseState =
        registry?.let { api -> runCatching { parseOrganise(api.organiseState()) }.getOrNull() } ?: OrganiseState()

    /**
     * Woken rows first (they came back to the top), then pinned ones, then the rest, each newest first.
     * What is snoozed is still listed: the screen's filter keeps it out of All and Unread.
     */
    fun chats(): Pair<List<Chat>, List<String>> {
        val chats = mutableListOf<Chat>()
        val failures = mutableListOf<String>()
        for (source in sources) {
            runCatching { read(source, null) }.fold({ chats += it.filter { chat -> !chat.archived } }, { failures += it.message ?: it.toString() })
        }
        val state = organise()
        val ordered = newestFirst(
            chats.map(state::apply), { it.woken }, { it.pinned },
            { if (it.woken) maxOf(it.lastActivityMS, it.snoozedUntilMS) else it.lastActivityMS },
        )
        return ordered to failures
    }

    /**
     * A network's chats from the snapshot. A network that is not Messenger is told to the engine when it is read, once
     * for each read, and told to have none when it fails: the engine links its chats and answers from what it was told.
     */
    private fun read(source: Source, api: EngineRegistry?): List<Chat> {
        val engine = api ?: registry
        if (engine == null || source.network == Accounts.HOME) return snapshot.chats(source)
        return snapshot.chats(source, engine) { chats ->
            engine.networkChanged(source.network, JSONArray(chats.map { it.toMemberJSON() }).toString())
        }
    }

    /** The chats of every network but Messenger, read (so that the engine is told of them), and what went wrong with the others. */
    private fun outside(api: EngineRegistry): Pair<List<Chat>, List<String>> {
        val failures = mutableListOf<String>()
        val chats = mutableListOf<Chat>()
        for (source in sources.filter { it.network != Accounts.HOME }) {
            runCatching { read(source, api) }.fold({ chats += it }, { failures += it.message ?: it.toString() })
        }
        return chats to failures
    }

    /**
     * One row per person, in the order the engine gives (woken, pinned, then newest). api is Messenger's engine, which keeps who is who for every network.
     * The second list says what went wrong with the networks that are missing.
     */
    fun rows(api: EngineRegistry): Pair<List<PersonRow>, List<String>> = rowsKnown(api).let { it.first to it.second }

    /** [rows], and whether the engine said who the people are: false when its answer failed and no chat is grouped. */
    fun rowsKnown(api: EngineRegistry): Triple<List<PersonRow>, List<String>, Boolean> {
        val (outside, failures) = outside(api)
        val state = organise()
        // Only the engine failing leaves the others in view: a payload the app cannot read is a bug, not "down".
        val rows = runCatching { api.people() }.fold({ parsePeopleRows(it) }, {
            return outside.map { chat ->
                PersonRow(0, chat.name, chat.preview, chat.lastActivityMS, chat.unread, chat.muted, chat.request, chat.key, listOf(chat))
            }.filter { !it.members[0].archived }.map { decorated(it, state) }.sortedByDescending { it.lastActivityMS }.let { rows ->
                Triple(rows, failures + (it.message ?: it.toString()), false)
            }
        })
        // The engine orders the rows: woken first, then pinned, then newest.
        return Triple(rows.map { decorated(it, state) }, failures, true)
    }

    /** The rows of a folder as the engine lists them, with the pins and snoozes the list shows. Fails for a folder that is not there. */
    fun folderRows(api: EngineFolders, folderID: Long): List<PersonRow> {
        val state = organise()
        return parsePeopleRows(api.folderPeople(folderID)).map { decorated(it, state) }
    }

    private fun decorated(row: PersonRow, state: OrganiseState) = row.copy(members = row.members.map(state::apply))

    private fun <T> newestFirst(items: List<T>, woken: (T) -> Boolean, pinned: (T) -> Boolean, activity: (T) -> Long): List<T> =
        items.sortedWith(compareByDescending(woken).thenByDescending(pinned).thenByDescending(activity))

    // What a screen asks of the inbox it is given: the engine behind it is the inbox's own, not passed in again.
    fun rows(): Pair<List<PersonRow>, List<String>> = rows(registryOrThrow())
    fun suggestions(): List<Suggestion> = suggestions(registryOrThrow())
    fun replyTargets(personID: Long): ReplyTargets = replyTargets(registryOrThrow(), personID)
    fun folderRows(folderID: Long): List<PersonRow> = folderRows(folderBook ?: throw IllegalStateException("This inbox has no folders."), folderID)
    fun folders(): List<Folder> = parseFolders((folderBook ?: throw IllegalStateException("This inbox has no folders.")).folders())

    private fun registryOrThrow() = registry ?: throw IllegalStateException("This inbox has no registry.")

    fun suggestions(api: EngineRegistry): List<Suggestion> {
        outside(api)
        return parseSuggestions(api.suggestions())
    }

    fun replyTargets(api: EngineRegistry, personID: Long): ReplyTargets {
        outside(api)
        return parseReplyTargets(api.replyTargets(personID))
    }

    /** One search over every network, newest first, and what went wrong with the networks that are missing from it. */
    fun search(query: String): Pair<List<SearchHit>, List<String>> {
        val hits = mutableListOf<SearchHit>()
        val failures = mutableListOf<String>()
        for (source in sources) {
            runCatching { source.searches?.searchMessages(query).orEmpty() }.fold({ hits += it }, { failures += it.message ?: it.toString() })
        }
        return hits.sortedWith(compareByDescending<SearchHit> { it.timestampMS }.thenBy { !it.isChat }) to failures
    }

    fun pin(key: ChatKey, pinned: Boolean) = registry!!.pin(key.network, key.id, pinned)
    fun snooze(key: ChatKey, untilMS: Long) = registry!!.snooze(key.network, key.id, untilMS)
    fun unsnooze(key: ChatKey) = registry!!.unsnooze(key.network, key.id)
}
