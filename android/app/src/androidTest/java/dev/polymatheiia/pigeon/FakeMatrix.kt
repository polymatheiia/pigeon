package dev.polymatheiia.pigeon

import java.io.File

/** [MatrixGateway] in memory. It keeps what it was asked in [calls]. */
class FakeMatrix(var login: MatrixSaved = MatrixSaved("access-1", "refresh-1", "@me:test", "DEVICE", "https://server", null)) : MatrixGateway {
    override var listener: MatrixListener = object : MatrixListener {}
    val calls = mutableListOf<String>()
    val roomsNow = mutableListOf<MatrixRoom>()
    val timelines = HashMap<String, MutableList<MatrixItem>>()
    /** What [older] puts in front, a room's batch at a time. */
    val history = HashMap<String, MutableList<List<MatrixItem>>>()
    val sent = mutableListOf<Pair<String, String>>()
    var server = MatrixServer("https://server", password = true, oauth = false, slidingSync = true)
    var trustNow = MatrixTrust(false, MatrixTrust.Recovery.OFF, otherDevices = false)
    var fails: String? = null
    /** How many more restores fail, as they do without a network. */
    @Volatile var unreachable = 0
    var content = "file content".toByteArray()

    private fun call(name: String) {
        calls.add(name)
        fails?.let { error(it) }
    }

    override fun probe() = server.also { call("probe") }
    override fun signInAs(saved: MatrixSaved) = call("signInAs ${saved.userID} ${saved.deviceID}")
    override fun loginPassword(user: String, password: String) = call("login $user")
    override fun oauthStart(create: Boolean) = "https://server/authorize?state=2".also { call("oauthStart create=$create") }
    override fun oauthFinish(callback: String) = call("oauthFinish $callback")
    override fun restore(saved: MatrixSaved) {
        login = saved
        call("restore ${saved.accessToken}")
        if (unreachable > 0) {
            unreachable--
            error("no network")
        }
    }
    override fun saved() = login
    /** How many more starts fail. */
    var startFails = 0
    override fun start() {
        call("start")
        if (startFails > 0) {
            startFails--
            error("the sync did not start")
        }
    }
    override fun logout() = call("logout")
    override fun close() { calls.add("close") }
    override fun rooms(): List<MatrixRoom> = roomsNow.toList()
    /** Rooms the client has and the room list does not yet. */
    val unlisted = mutableListOf<MatrixRoom>()
    override fun roomNow(roomID: String) = (roomsNow + unlisted).firstOrNull { it.id == roomID }
    /** The rooms whose timeline was opened and so is kept. */
    val opened = mutableSetOf<String>()
    override fun items(roomID: String): List<MatrixItem> = timelines[roomID].orEmpty().toList().also { opened.add(roomID) }
    override fun peek(roomID: String, eventID: String) = timelines[roomID].orEmpty().firstOrNull { it.eventID == eventID }
    override fun older(roomID: String): Boolean {
        call("older $roomID")
        val batches = history[roomID]
        if (batches.isNullOrEmpty()) return true
        timelines.getOrPut(roomID) { mutableListOf() }.addAll(0, batches.removeAt(batches.lastIndex))
        return false
    }
    /** Sending fails with this, and nothing else does. */
    var refuses: String? = null

    override fun send(roomID: String, type: String, content: String): String {
        call("send $roomID $type")
        refuses?.let { error(it) }
        sent.add(roomID to content)
        return "\$sent${sent.size}"
    }
    override fun toggleReaction(roomID: String, eventID: String, emoji: String) = call("toggle $eventID $emoji")
    override fun retry(roomID: String, id: String) = call("retry $roomID $id")
    /** Whether what is taken back had not gone out yet. */
    var abandons = true
    override fun abandon(roomID: String, id: String): Boolean {
        call("abandon $roomID $id")
        return abandons
    }
    override fun typing(roomID: String, on: Boolean) = call("typing $roomID $on")
    override fun redact(roomID: String, eventID: String) = call("redact $eventID")
    override fun markRead(roomID: String, private: Boolean) = call("read $roomID private=$private")
    override fun sendFile(roomID: String, file: MatrixUpload): String {
        call("sendFile ${File(file.path).name} ${File(file.path).readText()}")
        return "\$file"
    }
    override fun download(source: String, mime: String, into: File) {
        call("download $source")
        into.writeBytes(content)
    }
    override fun searchUsers(query: String) = listOf(Person("@$query:test", query))
    override fun direct(userID: String) = "!direct".also { call("direct $userID") }
    override fun group(name: String, userIDs: List<String>) = "!group".also { call("group $name") }
    override fun accept(roomID: String) = call("accept $roomID")
    override fun reject(roomID: String) {
        call("reject $roomID")
        roomsNow.removeAll { it.id == roomID }
    }
    override fun trust() = trustNow
    override fun acceptIdentity(userID: String) = call("acceptIdentity $userID")
    override fun requestVerification() = call("requestVerification")
    override fun acceptVerification() = call("acceptVerification")
    override fun startEmoji() = call("startEmoji")
    override fun confirmEmoji() = call("confirmEmoji")
    override fun cancelVerification() = call("cancelVerification")
    override fun recover(recoveryKey: String) = call("recover")
    /** Whether the keys get to the backup in time, and what holds the answer back. */
    @Volatile var uploads = true
    @Volatile var uploadHold: java.util.concurrent.CountDownLatch? = null
    override fun uploadKeys(limitMS: Long): Boolean {
        call("uploadKeys")
        uploadHold?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        return uploads
    }
    @Volatile var recoveryHold: java.util.concurrent.CountDownLatch? = null
    override fun enableRecovery(): String {
        call("enableRecovery")
        recoveryHold?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        return "EsT0 abcd"
    }
}

fun matrixRoom(id: String, name: String = "Alice", at: Long = 1000, invite: Boolean = false, muted: Boolean = false, direct: Boolean = true) =
    MatrixRoom(id, name, "hi", at, direct, unread = false, muted = muted, invite = invite, encrypted = true)

fun matrixItem(event: String, body: String = "hi", own: Boolean = false, at: Long = 1000, kind: MatrixKind = MatrixKind.TEXT) =
    MatrixItem(event, if (own) "@me:test" else "@alice:test", if (own) "Me" else "Alice", own, at, kind, body)
