package dev.polymatheiia.pigeon

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.*
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.matrix_sdk_common.BackgroundTaskFailureReason
import uniffi.matrix_sdk_crypto.CollectStrategy
import uniffi.matrix_sdk_crypto.IdentityState
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** The addresses the app registers itself with at a server that signs in through the browser. */
object MatrixOAuth {
    const val CLIENT_URI = "https://github.com/polymatheiia/pigeon"

    /** Its scheme is [CLIENT_URI]'s host backwards, as such servers ask. */
    const val REDIRECT_URI = "com.github.polymatheiia.pigeon:/oauth"
}

/** What the SDK needs once in a process, before its first client. Its logs go nowhere: they would name rooms. */
private object MatrixPlatform {
    private var done = false

    @Synchronized
    fun init(context: Context) {
        if (done) return
        System.loadLibrary("matrix_sdk_ffi")
        org.matrix.rustsdk.Android.init(context.applicationContext)
        initPlatform(TracingConfiguration(LogLevel.ERROR, emptyList(), emptyList(), false, null, null), false)
        done = true
    }
}

/**
 * [MatrixGateway] by matrix-rust-sdk. The SDK keeps everything it syncs, and the device's keys, in [dir], encrypted
 * with [key].
 */
class RustMatrixGateway(
    private val context: Context,
    private val server: String,
    private val dir: File,
    private val key: ByteArray,
    /** Message keys go only to devices that their owner has signed as theirs. */
    private val onlyVerified: Boolean = true,
) : MatrixGateway, ClientSessionDelegate {
    override var listener: MatrixListener = object : MatrixListener {}

    private var made: Client? = null
    private var sync: SyncService? = null
    private var verifier: SessionVerificationController? = null
    private var login: MatrixSaved? = null

    /** The login whose device a sign-in goes on as, after a soft logout. */
    private var again: MatrixSaved? = null

    /** The rooms in the SDK's order, kept up to date from its differences. */
    private val roomList = ArrayList<Room>()
    private val timelines = ConcurrentHashMap<String, Opened>()

    /** Objects the SDK stops telling things once they are collected. */
    private val handles = ArrayList<Any>()

    /** Holds [handle] until [close], or lets it go at once when that came first. */
    private fun keep(handle: Any) {
        val late = synchronized(handles) { closed.also { if (!it) handles.add(handle) } }
        if (late) release(handle)
    }

    private fun release(handle: Any) {
        runCatching {
            (handle as? TaskHandle)?.cancel()
            (handle as? AutoCloseable)?.close()
        }
    }

    private class Opened(val timeline: Timeline) {
        val items = ArrayList<TimelineItem>()
    }

    private val sending = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var resending: Job? = null

    /** Set for good by [close]: the key is cleared then, and the directory may be gone. */
    @Volatile private var closed = false

    private fun client(): Client = made ?: runBlocking {
        check(!closed) { "This login is closed" }
        MatrixPlatform.init(context)
        val data = File(dir, "data").apply { mkdirs() }
        val cache = File(dir, "cache").apply { mkdirs() }
        ClientBuilder()
            .serverNameOrHomeserverUrl(server)
            .sqliteStore(SqliteStoreBuilder(data.path, cache.path).key(key))
            .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.DISCOVER)
            .autoEnableCrossSigning(true)
            .autoEnableBackups(true)
            .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
            .roomKeyRecipientStrategy(if (onlyVerified) CollectStrategy.IDENTITY_BASED_STRATEGY else CollectStrategy.ALL_DEVICES)
            .setSessionDelegate(this@RustMatrixGateway)
            .build()
    }.also { made = it }

    override fun probe(): MatrixServer = runBlocking {
        val details = client().homeserverLoginDetails()
        MatrixServer(
            details.url(),
            details.supportsPasswordLogin(),
            details.supportsOauthLogin(),
            details.slidingSyncVersion() != SlidingSyncVersion.NONE,
        )
    }

    override fun signInAs(saved: MatrixSaved) {
        again = saved
    }

    override fun loginPassword(user: String, password: String) = runBlocking {
        client().login(user, password, DEVICE_NAME, again?.deviceID)
        signedIn()
    }

    override fun oauthStart(create: Boolean): String = runBlocking {
        val config = OAuthConfiguration(
            "Pigeon", MatrixOAuth.REDIRECT_URI, MatrixOAuth.CLIENT_URI, null, null, null, emptyMap(),
        )
        client().urlForOauth(
            config, if (create) OAuthPrompt.Create else null, again?.let { "mxid:${it.userID}" }, again?.deviceID, null,
        ).use { it.loginUrl() }
    }

    override fun oauthFinish(callback: String) = runBlocking {
        client().loginWithOauthCallback(callback)
        signedIn()
    }

    override fun restore(saved: MatrixSaved) = runBlocking {
        login = saved
        client().restoreSession(
            Session(saved.accessToken, saved.refreshToken, saved.userID, saved.deviceID, saved.homeserver, saved.oauthData, SlidingSyncVersion.STABLE),
        )
        signedIn()
    }

    private suspend fun signedIn() {
        client().setDelegate(object : ClientDelegate {
            override fun didReceiveAuthError(isSoftLogout: Boolean) = listener.signedOut(isSoftLogout)
            override fun onBackgroundTaskErrorReport(taskName: String, error: BackgroundTaskFailureReason) {}
        })?.let(::keep)
    }

    override fun saved(): MatrixSaved = saved(client().session())

    private fun saved(session: Session) = MatrixSaved(
        session.accessToken, session.refreshToken, session.userId, session.deviceId, session.homeserverUrl, session.oauthData,
    )

    override fun retrieveSessionFromKeychain(userId: String): Session {
        val kept = checkNotNull(login) { "no login" }
        return Session(kept.accessToken, kept.refreshToken, kept.userID, kept.deviceID, kept.homeserver, kept.oauthData, SlidingSyncVersion.STABLE)
    }

    override fun saveSessionInKeychain(session: Session) {
        saved(session).also { login = it }.let(listener::savedChanged)
    }

    override fun start() = runBlocking {
        val client = client()
        client.encryption().waitForE2eeInitializationTasks()
        client.registerNotificationHandler(object : SyncNotificationListener {
            override fun onNotification(notification: NotificationItem, roomId: String) {
                when (val event = notification.event) {
                    is NotificationEvent.Timeline -> listener.notification(roomId, event.event.eventId())
                    is NotificationEvent.Invite -> listener.roomsChanged()
                }
            }
        })
        verifier = client.getSessionVerificationController().also { it.setDelegate(verificationDelegate) }
        val service = client.syncService().withOfflineMode().finish()
        sync = service
        val list = service.roomListService().allRooms()
        val result = list.entriesWithDynamicAdapters(PAGE_OF_ROOMS, object : RoomListEntriesListener {
            override fun onUpdate(roomEntriesUpdate: List<RoomListEntriesUpdate>) {
                synchronized(roomList) { roomEntriesUpdate.forEach(::apply) }
                listener.roomsChanged()
            }
        })
        result.controller().setFilter(RoomListEntriesDynamicFilterKind.NonLeft)
        keep(list)
        keep(result)
        // The SDK stops a room's queue at a failure and leaves it to the app to start it again. Subscribing also
        // wakes what an earlier run left unsent.
        keep(client.subscribeToSendQueueStatus(object : SendQueueRoomErrorListener {
            override fun onError(roomId: String, error: ClientException) = resendLater(client)
        }))
        service.start()
    }

    @Synchronized
    private fun resendLater(client: Client) {
        if (resending?.isActive == true) return
        resending = scope.launch {
            delay(RESEND_MS)
            // A failure from here on may be of a queue that is started below: it asks for another round.
            synchronized(this@RustMatrixGateway) { resending = null }
            runCatching { client.enableAllSendQueues(true) }
        }
    }

    private fun apply(update: RoomListEntriesUpdate) {
        when (update) {
            is RoomListEntriesUpdate.Append -> roomList.addAll(update.values)
            is RoomListEntriesUpdate.Clear -> roomList.clear()
            is RoomListEntriesUpdate.PushFront -> roomList.add(0, update.value)
            is RoomListEntriesUpdate.PushBack -> roomList.add(update.value)
            is RoomListEntriesUpdate.PopFront -> roomList.removeAt(0)
            is RoomListEntriesUpdate.PopBack -> roomList.removeAt(roomList.lastIndex)
            is RoomListEntriesUpdate.Insert -> roomList.add(update.index.toInt(), update.value)
            is RoomListEntriesUpdate.Set -> roomList[update.index.toInt()] = update.value
            is RoomListEntriesUpdate.Remove -> roomList.removeAt(update.index.toInt())
            is RoomListEntriesUpdate.Truncate -> roomList.subList(update.length.toInt(), roomList.size).clear()
            is RoomListEntriesUpdate.Reset -> { roomList.clear(); roomList.addAll(update.values) }
        }
    }

    override fun logout() = runBlocking {
        sync?.stop()
        client().logout()
    }

    override fun close() {
        val held = synchronized(handles) {
            closed = true
            handles.toList().also { handles.clear() }
        }
        scope.coroutineContext.cancelChildren()
        // What the SDK still calls back to first, then what it runs, and the client last.
        held.forEach(::release)
        runCatching { runBlocking { sync?.stop() } }
        runCatching { sync?.close() }
        sync = null
        runCatching { verifier?.close() }
        verifier = null
        timelines.values.forEach { runCatching { it.timeline.close() } }
        timelines.clear()
        synchronized(roomList) { roomList.clear() }
        runCatching { made?.close() }
        made = null
        key.fill(0)
    }

    override fun rooms(): List<MatrixRoom> = runBlocking {
        synchronized(roomList) { roomList.toList() }.mapNotNull { room -> runCatching { read(room) }.getOrNull() }
    }

    override fun roomNow(roomID: String): MatrixRoom? = runBlocking { client().getRoom(roomID)?.let { read(it) } }

    private suspend fun read(room: Room): MatrixRoom? {
        val info = room.roomInfo()
        if (info.isSpace || info.membership == Membership.LEFT || info.membership == Membership.BANNED) return null
        var preview = ""
        var at = 0L
        var incoming = 0L
        when (val latest = room.latestEvent()) {
            is LatestEventValue.Remote -> {
                preview = previewOf(latest.content)
                at = latest.timestamp.toLong()
                if (!latest.isOwn) incoming = at
            }
            is LatestEventValue.Local -> {
                preview = previewOf(latest.content)
                at = latest.timestamp.toLong()
            }
            else -> {}
        }
        return MatrixRoom(
            info.id,
            info.displayName ?: info.id,
            preview,
            at,
            info.isDm,
            info.isMarkedUnread || info.numUnreadMessages > 0u,
            info.cachedUserDefinedNotificationMode == RoomNotificationMode.MUTE,
            info.membership == Membership.INVITED,
            // Not known yet is not encrypted: no lock is shown on what may be plain, see encryptionUnknown.
            info.encryptionState != EncryptionState.NOT_ENCRYPTED && info.encryptionState != EncryptionState.UNKNOWN,
            incoming,
            encryptionUnknown = info.encryptionState == EncryptionState.UNKNOWN,
        )
    }

    private fun previewOf(content: TimelineItemContent): String = (content as? TimelineItemContent.MsgLike)?.let {
        when (val kind = it.content.kind) {
            is MsgLikeKind.Message -> kind.content.body
            is MsgLikeKind.Sticker -> kind.body
            is MsgLikeKind.Poll -> kind.question
            else -> ""
        }
    } ?: ""

    private fun room(roomID: String): Room = checkNotNull(client().getRoom(roomID)) { "That chat is not there any more" }

    private fun opened(roomID: String): Opened = timelines[roomID] ?: synchronized(timelines) {
        timelines[roomID] ?: runBlocking {
            val room = room(roomID)
            runCatching { sync?.roomListService()?.setRoomSubscriptions(timelines.keys.toList() + roomID) }
            val opened = Opened(room.timeline())
            keep(opened.timeline.addListener(object : TimelineListener {
                override fun onUpdate(diff: List<TimelineDiff>) {
                    synchronized(opened.items) { diff.forEach { apply(opened.items, it) } }
                    listener.timelineChanged(roomID)
                }
            }))
            if (room.latestEncryptionState() != EncryptionState.NOT_ENCRYPTED) {
                keep(room.subscribeToIdentityStatusChanges(object : IdentityStatusChangeListener {
                    override fun call(identityStatusChange: List<IdentityStatusChange>) {
                        for (change in identityStatusChange) {
                            if (change.changedTo == IdentityState.PIN_VIOLATION || change.changedTo == IdentityState.VERIFICATION_VIOLATION) {
                                listener.identityChanged(roomID, change.userId)
                            }
                        }
                    }
                }))
            }
            timelines[roomID] = opened
            // [close] may have gone through the open ones already.
            if (closed) {
                timelines.remove(roomID)
                runCatching { opened.timeline.close() }
                error("This login is closed")
            }
            opened
        }
    }

    private fun apply(items: MutableList<TimelineItem>, diff: TimelineDiff) {
        when (diff) {
            is TimelineDiff.Append -> items.addAll(diff.values)
            is TimelineDiff.Clear -> items.clear()
            is TimelineDiff.PushFront -> items.add(0, diff.value)
            is TimelineDiff.PushBack -> items.add(diff.value)
            is TimelineDiff.PopFront -> items.removeAt(0)
            is TimelineDiff.PopBack -> items.removeAt(items.lastIndex)
            is TimelineDiff.Insert -> items.add(diff.index.toInt(), diff.value)
            is TimelineDiff.Set -> items[diff.index.toInt()] = diff.value
            is TimelineDiff.Remove -> items.removeAt(diff.index.toInt())
            is TimelineDiff.Truncate -> items.subList(diff.length.toInt(), items.size).clear()
            is TimelineDiff.Reset -> { items.clear(); items.addAll(diff.values) }
        }
    }

    override fun items(roomID: String): List<MatrixItem> = read(opened(roomID).items)

    private fun read(items: List<TimelineItem>): List<MatrixItem> =
        synchronized(items) { items.toList() }.mapNotNull { it.asEvent()?.let(::item) }

    override fun peek(roomID: String, eventID: String): MatrixItem? {
        // An open timeline may not have the event yet either.
        if (timelines.containsKey(roomID)) return runBlocking { awaited(eventID) { items(roomID) } }
        return runBlocking {
            room(roomID).timeline().use { timeline ->
                val items = ArrayList<TimelineItem>()
                val handle = timeline.addListener(object : TimelineListener {
                    override fun onUpdate(diff: List<TimelineDiff>) {
                        synchronized(items) { diff.forEach { apply(items, it) } }
                    }
                })
                try {
                    awaited(eventID) { read(items) }
                } finally {
                    handle.cancel()
                    handle.close()
                }
            }
        }
    }

    /** The event of [eventID] among what [items] gives, waiting a moment for it to get there. */
    private suspend fun awaited(eventID: String, items: () -> List<MatrixItem>): MatrixItem? {
        var found: MatrixItem? = null
        var polls = 0
        while (found == null && polls++ < PEEK_POLLS) {
            found = items().firstOrNull { it.eventID == eventID }
            if (found == null) delay(SEND_POLL_MS)
        }
        return found
    }

    private fun item(event: EventTimelineItem): MatrixItem? {
        val id = when (val of = event.eventOrTransactionId) {
            is EventOrTransactionId.EventId -> of.eventId
            is EventOrTransactionId.TransactionId -> of.transactionId
        }
        val base = MatrixItem(
            id,
            event.sender,
            nameOf(event.senderProfile, event.sender),
            event.isOwn,
            event.timestamp.toLong(),
            MatrixKind.OTHER,
            "",
            // Red or grey: something about the sending device does not check out.
            unverified = !event.isOwn && event.lazyProvider.getShields(false) != ShieldState.None,
            status = when (val state = event.localSendState) {
                null, is EventSendState.Sent -> "sent"
                is EventSendState.NotSentYet -> "pending"
                // One that could pass, as without a network, is still on its way: the queue tries again.
                is EventSendState.SendingFailed -> if (state.isRecoverable) "pending" else "failed"
            },
        )
        return when (val content = event.content) {
            is TimelineItemContent.CallInvite, is TimelineItemContent.RtcNotification -> base.copy(kind = MatrixKind.CALL)
            is TimelineItemContent.MsgLike -> {
                val like = content.content
                val with = base.copy(
                    replyTo = like.inReplyTo?.let(::quote),
                    threadRoot = like.threadRoot,
                    reactions = event.reactions.map { reaction ->
                        val senders = reaction.senders.map { it.senderId }
                        MatrixReaction(reaction.key, senders, client().userId() in senders)
                    },
                )
                when (val kind = like.kind) {
                    is MsgLikeKind.Message -> message(with, kind.content)
                    is MsgLikeKind.Redacted -> with.copy(kind = MatrixKind.DELETED)
                    is MsgLikeKind.UnableToDecrypt -> with.copy(kind = MatrixKind.UNDECRYPTABLE)
                    is MsgLikeKind.Sticker -> with.copy(kind = MatrixKind.TEXT, body = kind.body)
                    is MsgLikeKind.Poll -> with.copy(kind = MatrixKind.TEXT, body = kind.question)
                    else -> with
                }
            }
            // Joins, renames and the other room events have no line.
            else -> null
        }
    }

    private fun nameOf(profile: ProfileDetails, id: String) = (profile as? ProfileDetails.Ready)?.displayName ?: id

    private fun quote(reply: InReplyToDetails): Quote = reply.use {
        when (val original = it.event()) {
            is EmbeddedEventDetails.Ready -> {
                val kind = (original.content as? TimelineItemContent.MsgLike)?.content?.kind
                Quote(
                    it.eventId(),
                    nameOf(original.senderProfile, original.sender),
                    previewOf(original.content),
                    unsent = kind is MsgLikeKind.Redacted,
                )
            }
            else -> Quote(it.eventId(), missing = true)
        }
    }

    private fun message(base: MatrixItem, content: MessageContent): MatrixItem {
        val text = base.copy(kind = MatrixKind.TEXT, body = content.body, edited = content.isEdited)
        fun file(kind: MediaKind, name: String, caption: String?, mime: String?, size: ULong?, source: MediaSource, width: ULong? = null, height: ULong? = null, duration: java.time.Duration? = null) =
            text.copy(
                kind = MatrixKind.FILE,
                body = caption.orEmpty(),
                file = MatrixFile(
                    kind, name, mime.orEmpty(), size?.toLong() ?: 0, source.toJson(),
                    width?.toInt() ?: 0, height?.toInt() ?: 0, duration?.toMillis() ?: 0,
                ),
            )
        return when (val type = content.msgType) {
            is MessageType.Image -> type.content.let { file(MediaKind.PHOTO, it.filename, it.caption, it.info?.mimetype, it.info?.size, it.source, it.info?.width, it.info?.height) }
            is MessageType.Video -> type.content.let { file(MediaKind.VIDEO, it.filename, it.caption, it.info?.mimetype, it.info?.size, it.source, it.info?.width, it.info?.height, it.info?.duration) }
            is MessageType.Audio -> type.content.let { file(if (it.voice != null) MediaKind.VOICE else MediaKind.AUDIO, it.filename, it.caption, it.info?.mimetype, it.info?.size, it.source, duration = it.info?.duration) }
            is MessageType.File -> type.content.let { file(MediaKind.FILE, it.filename, it.caption, it.info?.mimetype, it.info?.size, it.source) }
            else -> text
        }
    }

    override fun older(roomID: String): Boolean = runBlocking { opened(roomID).timeline.paginateBackwards(OLDER.toUShort()) }

    override fun send(roomID: String, type: String, content: String): String = runBlocking { room(roomID).sendRaw(type, content) }

    override fun toggleReaction(roomID: String, eventID: String, emoji: String) {
        runBlocking { opened(roomID).timeline.toggleReaction(EventOrTransactionId.EventId(eventID), emoji) }
    }

    override fun retry(roomID: String, id: String) = runBlocking {
        opened(roomID).timeline.retrySend(EventOrTransactionId.TransactionId(id), SendTarget.Event)
        // A failure that could pass turns the room's queue off.
        room(roomID).enableSendQueue(true)
    }

    override fun abandon(roomID: String, id: String): Boolean = runBlocking {
        opened(roomID).timeline.abortSend(EventOrTransactionId.TransactionId(id), SendTarget.Event)
    }

    override fun acceptIdentity(userID: String) = runBlocking {
        checkNotNull(client().encryption().userIdentity(userID, true)) { "Their identity cannot be read" }.use {
            // Someone verified before stays refused until that is withdrawn; anyone else only has to be pinned anew.
            if (it.hasVerificationViolation()) it.withdrawVerification()
            it.pin()
        }
    }
    override fun typing(roomID: String, on: Boolean) = runBlocking { room(roomID).typingNotice(on) }
    override fun redact(roomID: String, eventID: String) = runBlocking { room(roomID).redact(eventID, null) }

    override fun markRead(roomID: String, private: Boolean) =
        runBlocking { room(roomID).markAsRead(if (private) ReceiptType.READ_PRIVATE else ReceiptType.READ) }

    override fun sendFile(roomID: String, file: MatrixUpload): String = runBlocking { sending.withLock { queued(roomID, file) } }

    /** Sends [file], and knows it by the ID the queue gives it: a name says nothing about which upload is which. */
    private suspend fun queued(roomID: String, file: MatrixUpload): String {
        val timeline = opened(roomID).timeline
        val path = File(file.path)
        val params = UploadParameters(UploadSource.File(file.path), null, null, null, null)
        val size = path.length().toULong()
        val width = file.width.takeIf { it > 0 }?.toULong()
        val height = file.height.takeIf { it > 0 }?.toULong()
        val duration = file.durationMS.takeIf { it > 0 }?.let(java.time.Duration::ofMillis)
        // What the room's queue took meanwhile, and the events that became of it. Only one upload goes on at a time (see
        // [sending]), but a reaction goes through the queue too: the one that shows as a file is this one.
        val taken = CopyOnWriteArrayList<String>()
        val sent = ConcurrentHashMap<String, String>()
        val removed = ConcurrentHashMap.newKeySet<String>()
        val live = AtomicBoolean()
        // Subscribing tells of what waits already, before it returns: that is some earlier upload.
        val watched = client().subscribeToSendQueueUpdates(object : SendQueueRoomUpdateListener {
            override fun onUpdate(roomId: String, update: RoomSendQueueUpdate) {
                if (roomId != roomID || !live.get()) return
                when (update) {
                    is RoomSendQueueUpdate.NewLocalEvent -> taken.addIfAbsent(update.transactionId)
                    is RoomSendQueueUpdate.SentEvent -> sent[update.transactionId] = update.eventId
                    is RoomSendQueueUpdate.CancelledLocalEvent -> removed.add(update.transactionId)
                    else -> {}
                }
            }
        })
        live.set(true)
        try {
            when (file.kind) {
                MediaKind.PHOTO -> timeline.sendImage(params, null, ImageInfo(height, width, file.mime, size, null, null, null, null))
                MediaKind.VIDEO -> timeline.sendVideo(params, null, VideoInfo(duration, height, width, file.mime, size, null, null, null))
                MediaKind.VOICE -> timeline.sendVoiceMessage(params, AudioInfo(duration, size, file.mime), emptyList())
                MediaKind.AUDIO -> timeline.sendAudio(params, AudioInfo(duration, size, file.mime))
                MediaKind.FILE -> timeline.sendFile(params, FileInfo(file.mime, size, null, null))
            }.join()
            // From here the upload is the queue's: it goes on, over a restart too. Only what it gave up on for good is a
            // failure; to call anything else one would have the owner send the file a second time.
            var id: String? = null
            var polls = 0
            while (polls++ < SEND_POLLS) {
                // Closed meanwhile, the client answers nothing more, and the queue goes on with the file at the next start.
                val now = runCatching { items(roomID) }.getOrNull() ?: break
                id = id ?: taken.firstOrNull { one -> now.any { it.file != null && (it.eventID == one || it.eventID == sent[one]) } }
                if (id != null) {
                    // The owner took it back: that is no failure.
                    if (sent.containsKey(id) || id in removed) break
                    if (now.firstOrNull { it.eventID == id }?.status == "failed") {
                        timeline.abortSend(EventOrTransactionId.TransactionId(id), SendTarget.Event)
                        error("The file was not sent")
                    }
                    if (runCatching { !room(roomID).isSendQueueEnabled() }.getOrDefault(true)) break
                }
                delay(SEND_POLL_MS)
            }
            // Never seen in the timeline: the queue's newest is the best guess.
            val ours = checkNotNull(id ?: taken.lastOrNull()) { "The file was not sent" }
            return sent[ours] ?: ours
        } finally {
            watched.cancel()
            watched.close()
        }
    }

    override fun download(source: String, mime: String, into: File) = runBlocking {
        MediaSource.fromJson(source).use { media ->
            client().getMediaFile(media, null, mime.ifEmpty { "application/octet-stream" }, false, into.parent, null).use {
                check(it.persist(into.path)) { "The file could not be kept" }
            }
        }
    }

    override fun searchUsers(query: String): List<Person> = runBlocking {
        client().searchUsers(query, 20u).results.map { Person(it.userId, it.displayName ?: it.userId) }
    }

    override fun direct(userID: String): String = runBlocking {
        client().getDmRoom(userID)?.id() ?: create(null, listOf(userID), true)
    }

    override fun group(name: String, userIDs: List<String>): String = runBlocking { create(name, userIDs, false) }

    private suspend fun create(name: String?, invite: List<String>, direct: Boolean): String = client().createRoom(
        CreateRoomParameters(
            name = name,
            isEncrypted = true,
            isDirect = direct,
            visibility = RoomVisibility.Private,
            preset = if (direct) RoomPreset.TRUSTED_PRIVATE_CHAT else RoomPreset.PRIVATE_CHAT,
            invite = invite,
        ),
    )

    override fun accept(roomID: String) = runBlocking { room(roomID).join() }

    override fun reject(roomID: String) = runBlocking {
        val room = room(roomID)
        room.leave()
        room.forget()
    }

    override fun trust(): MatrixTrust = runBlocking {
        val encryption = client().encryption()
        encryption.waitForE2eeInitializationTasks()
        MatrixTrust(
            encryption.verificationState() == VerificationState.VERIFIED,
            when (encryption.recoveryState()) {
                RecoveryState.ENABLED -> MatrixTrust.Recovery.ON
                RecoveryState.DISABLED -> MatrixTrust.Recovery.OFF
                RecoveryState.INCOMPLETE -> MatrixTrust.Recovery.INCOMPLETE
                RecoveryState.UNKNOWN -> MatrixTrust.Recovery.UNKNOWN
            },
            runCatching { encryption.hasDevicesToVerifyAgainst() }.getOrDefault(false),
        )
    }

    private fun controller() = checkNotNull(verifier) { "Not signed in" }
    override fun requestVerification() = runBlocking { controller().requestDeviceVerification() }
    override fun acceptVerification() = runBlocking { controller().acceptVerificationRequest() }
    override fun startEmoji() = runBlocking { controller().startSasVerification() }
    override fun confirmEmoji() = runBlocking { controller().approveVerification() }
    override fun cancelVerification() = runBlocking { controller().cancelVerification() }

    private val verificationDelegate = object : SessionVerificationControllerDelegate {
        override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) {
            // Only the owner's own devices are verified from here.
            if (details.senderProfile.userId != client().userId()) return
            runCatching { runBlocking { controller().acknowledgeVerificationRequest(details.senderProfile.userId, details.flowId) } }
            listener.verification(MatrixVerification.Requested(details.deviceDisplayName ?: details.deviceId))
        }

        override fun didAcceptVerificationRequest() = listener.verification(MatrixVerification.Accepted)
        override fun didStartSasVerification() {}

        override fun didReceiveVerificationData(data: SessionVerificationData) {
            if (data is SessionVerificationData.Emojis) {
                listener.verification(MatrixVerification.Emojis(data.emojis.map { it.symbol() to it.description() }))
            }
        }

        override fun didFail() = listener.verification(MatrixVerification.Cancelled)
        override fun didCancel() = listener.verification(MatrixVerification.Cancelled)
        override fun didFinish() = listener.verification(MatrixVerification.Done)
    }

    override fun recover(recoveryKey: String) = runBlocking { client().encryption().recover(recoveryKey) }

    override fun enableRecovery(): String = runBlocking {
        client().encryption().enableRecovery(false, null, object : EnableRecoveryProgressListener {
            override fun onUpdate(status: EnableRecoveryProgress) {}
        })
    }

    /** The SDK's wait ends when nothing is left to upload, and throws when it cannot upload. */
    override fun uploadKeys(limitMS: Long): Boolean = runBlocking {
        val encryption = client().encryption()
        withTimeoutOrNull(limitMS) { encryption.waitForBackupUploadSteadyState(null) } != null
    }

    private companion object {
        const val DEVICE_NAME = "Pigeon (Android)"
        val PAGE_OF_ROOMS = 10_000u
        const val OLDER = 30
        const val SEND_POLLS = 1200
        /** How long after a send that could not go out the queues are started again. */
        const val RESEND_MS = 10_000L
        const val SEND_POLL_MS = 100L
        const val PEEK_POLLS = 20
    }
}
