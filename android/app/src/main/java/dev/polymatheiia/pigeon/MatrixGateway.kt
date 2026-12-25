package dev.polymatheiia.pigeon

import java.io.Closeable
import java.io.File

/**
 * What the app needs of a Matrix SDK, in its own plain types, as [TdTransport] is for Telegram: [RustMatrixGateway]
 * is the SDK, tests use a fake. One is one account. Calls block and throw with the reason; none belongs on the main
 * thread. The [listener] is called on the SDK's threads.
 */
interface MatrixGateway : Closeable {
    var listener: MatrixListener

    /** What a server offers, asked before a login. */
    fun probe(): MatrixServer

    /** The sign-in to come is of the same device as [saved], on the same stores. */
    fun signInAs(saved: MatrixSaved)

    fun loginPassword(user: String, password: String)

    /** The page to open in the browser. */
    fun oauthStart(create: Boolean = false): String

    /** [callback] is the whole address the browser came back with. */
    fun oauthFinish(callback: String)

    fun restore(saved: MatrixSaved)

    /** What [restore] takes later. Only after a login or a restore. */
    fun saved(): MatrixSaved

    fun start()

    /** Ends the login on the server. */
    fun logout()

    fun rooms(): List<MatrixRoom>

    /** One room by itself, asked of the client: [rooms] may not have heard of it, or of its news, yet. */
    fun roomNow(roomID: String): MatrixRoom?

    /** The loaded part of a room's timeline, oldest first. Opening a room is the first call for it. */
    fun items(roomID: String): List<MatrixItem>

    /** One message of a room, or null. A room that was not open is closed again: each open one holds listeners. */
    fun peek(roomID: String, eventID: String): MatrixItem?

    /** Loads older ones. True when the start of the room is reached. */
    fun older(roomID: String): Boolean

    /** Sends an event, encrypted if the room is, and returns its ID. [content] is its JSON. */
    fun send(roomID: String, type: String, content: String): String

    /** Adds the owner's reaction, or takes it back if it is there. */
    fun toggleReaction(roomID: String, eventID: String, emoji: String)

    /** Sends again what the send queue gave up on. [id] is the item's: it is not an event yet. */
    fun retry(roomID: String, id: String)

    /** Takes back what is not sent yet, or was given up on. False when it was sent meanwhile. [id] as in [retry]. */
    fun abandon(roomID: String, id: String): Boolean

    fun typing(roomID: String, on: Boolean)
    fun redact(roomID: String, eventID: String)
    fun markRead(roomID: String, private: Boolean)

    /** Sends a file and returns its event ID. */
    fun sendFile(roomID: String, file: MatrixUpload): String

    /** Writes the file of [source] (from [MatrixFile.source]) to [into], plain. */
    fun download(source: String, mime: String, into: File)

    fun searchUsers(query: String): List<Person>

    /** The one-to-one room with a person, made (encrypted) if there is none. */
    fun direct(userID: String): String

    /** A new private, encrypted room with these people invited. */
    fun group(name: String, userIDs: List<String>): String
    fun accept(roomID: String)

    /** Turns an invite down and forgets the room. */
    fun reject(roomID: String)

    fun trust(): MatrixTrust

    /** The owner takes a contact's new identity as theirs: sending to them goes on. */
    fun acceptIdentity(userID: String)

    /** Asks the owner's other devices to verify this one. */
    fun requestVerification()

    /** Accepts the request that came in, or goes on to the emoji once the other side accepted ours. */
    fun acceptVerification()
    fun startEmoji()
    fun confirmEmoji()
    fun cancelVerification()

    /** Unlocks what the other devices left on the server, with the recovery key. */
    fun recover(recoveryKey: String)

    /** Turns the key backup on and returns the new recovery key, which is shown once and kept nowhere. */
    fun enableRecovery(): String

    /** Waits until the key backup has every key; false when that did not happen within [limitMS]. */
    fun uploadKeys(limitMS: Long): Boolean
}

interface MatrixListener {
    /** The list of rooms or something in it changed. */
    fun roomsChanged() {}

    /** A room's loaded timeline changed. */
    fun timelineChanged(roomID: String) {}

    /** The account's push rules say that this new event is one to tell the owner about. */
    fun notification(roomID: String, eventID: String) {}

    /** The server no longer takes the login. [soft]: the same device may sign in again. */
    fun signedOut(soft: Boolean) {}

    /** The tokens were renewed and are to be saved. */
    fun savedChanged(saved: MatrixSaved) {}

    /** Someone in a room has a new identity: what was verified about them is no longer so. */
    fun identityChanged(roomID: String, userID: String) {}

    fun verification(step: MatrixVerification) {}

    /** A sign-in went through: an account that had stopped runs again. */
    fun signedIn() {}
}

/** What keeps a login. It holds tokens: it is only ever written sealed. */
data class MatrixSaved(
    val accessToken: String,
    val refreshToken: String?,
    val userID: String,
    val deviceID: String,
    val homeserver: String,
    val oauthData: String?,
)

data class MatrixServer(val url: String, val password: Boolean, val oauth: Boolean, val slidingSync: Boolean)

data class MatrixRoom(
    val id: String,
    val name: String,
    val preview: String,
    val lastActivityMS: Long,
    val isDirect: Boolean,
    val unread: Boolean,
    val muted: Boolean,
    val invite: Boolean,
    val encrypted: Boolean,
    val lastIncomingMS: Long = 0,
    /** Whether it is encrypted is not known yet: [encrypted] is false then. */
    val encryptionUnknown: Boolean = false,
)

enum class MatrixKind { TEXT, FILE, DELETED, UNDECRYPTABLE, CALL, OTHER }

data class MatrixItem(
    val eventID: String,
    val senderID: String,
    val senderName: String,
    val own: Boolean,
    val timestampMS: Long,
    val kind: MatrixKind,
    val body: String,
    val file: MatrixFile? = null,
    val replyTo: Quote? = null,
    /** The first message of the thread this one is in, or null. */
    val threadRoot: String? = null,
    val edited: Boolean = false,
    val reactions: List<MatrixReaction> = emptyList(),
    /** "sent", "pending" or "failed". */
    val status: String = "sent",
    /** The device that sent it is not one its owner has vouched for. */
    val unverified: Boolean = false,
)

data class MatrixReaction(val emoji: String, val senders: List<String>, val mine: Boolean)

/** [source] is the SDK's description of where the file is and how to decrypt it: it is as secret as the file. */
data class MatrixFile(
    val kind: MediaKind,
    val name: String,
    val mime: String,
    val size: Long,
    val source: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMS: Long = 0,
)

data class MatrixUpload(
    val path: String,
    val kind: MediaKind,
    val mime: String,
    val width: Int,
    val height: Int,
    val durationMS: Long,
)

/** Whether this device is verified, and whether there is a key backup. */
data class MatrixTrust(val verified: Boolean, val recovery: Recovery, val otherDevices: Boolean) {
    enum class Recovery { OFF, ON, INCOMPLETE, UNKNOWN }
}

sealed interface MatrixVerification {
    /** Another device of the owner asks to verify with this one. */
    data class Requested(val device: String) : MatrixVerification
    data object Accepted : MatrixVerification
    data class Emojis(val emojis: List<Pair<String, String>>) : MatrixVerification
    data object Done : MatrixVerification
    data object Cancelled : MatrixVerification
}
