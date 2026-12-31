package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/** Nothing that touches the network or the disk is asked for more often than this. */
private const val MAX_FETCHES = 2

/**
 * Of those, at most this many are ones the screen asked for on its own. A photo that is gone from the
 * network can make the library ask for the whole thread, so these go one at a time; the owner's own
 * taps may use the other place.
 */
private const val MAX_AUTOMATIC = 1

/** The widest a photo is shown, in dp. */
private const val PHOTO_DP = 240

private const val REQUEST_SAVE = 4001

// Control, format (which holds the bidi overrides), private-use and surrogate characters, and the
// line and paragraph separators. Not "any other": a newer emoji is unassigned here, and is a name too.
private const val INVISIBLE = "\\p{Cc}\\p{Cf}\\p{Co}\\p{Cs}\\u2028\\u2029"
private val CONTROL = Regex("[$INVISIBLE]+")
private val UNSAFE_IN_NAMES = Regex("[/\\\\:$INVISIBLE]+")

/** At most max characters, without splitting a surrogate pair. */
private fun String.cut(max: Int): String = take(max).let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }

/** A label for a file's name: one line of at most 300 characters. It is never used as a path. */
fun displayName(name: String): String = name.replace(CONTROL, " ").trim().cut(300).trim().ifEmpty { "File" }

/** A name for another app to show or suggest: it has no separator and does not hide. The extension survives a cut. */
fun safeFileName(name: String): String {
    val clean = name.replace(UNSAFE_IN_NAMES, "_").trimStart('.', ' ').trim()
    val dot = clean.lastIndexOf('.')
    val extension = if (dot > 0 && clean.length - dot <= 11) clean.substring(dot) else ""
    val cut = if (clean.length <= 100) clean else clean.dropLast(extension.length).cut(100 - extension.length) + extension
    return cut.ifEmpty { "File" }
}

/** A wanted file. auto means that the screen wanted it: it is let go when its rows are. */
internal class Job(val ref: MessageRef, val auto: Boolean, val by: Any) {
    var started = false
}

/**
 * The fetches of this process. A recreated thread has new rows, and what the old ones asked for
 * is still going on: a download the owner tapped keeps running, counts against the limit and is
 * shown by the new rows as running, and its message is not asked for a second time. What a screen
 * asked for on its own is cancelled with it, and the new rows ask again once that has returned.
 *
 * A file that could not be had is remembered here, not by the rows: a screen that is turned, left and
 * opened again does not ask for it again by itself. Only a tap by the owner on that row does.
 */
internal object Fetches {
    internal var running = 0
    internal val ending = mutableSetOf<MessageRef>()
    internal val progress = mutableMapOf<MessageRef, Pair<Long, Long>>()
    internal val jobs = LinkedHashMap<MessageRef, Job>()

    /** How many of the running fetches are ones that the screen asked for on its own. */
    internal var automatic = 0

    /** Files whose fetch failed, and files the owner stopped. Neither is asked for again but by the owner. */
    internal val failed = mutableSetOf<MessageRef>()
    internal val stopped = mutableSetOf<MessageRef>()

    /** Calls that were started before a reset do not count after it. */
    internal var generation = 0

    /** The rows that are shown, and so wait for a free place. */
    internal var rows: MediaRows? = null

    /** For tests. */
    fun reset() {
        generation++
        running = 0
        automatic = 0
        failed.clear()
        stopped.clear()
        ending.clear()
        progress.clear()
        jobs.clear()
        rows = null
    }
}

/**
 * What the media rows of a thread know: which files are being fetched, which failed,
 * what plays. It runs on the main thread. Files are asked for only when a row on
 * screen needs one, or the owner taps.
 */
internal class MediaRows(
    private val activity: Activity,
    /** Which message of which account a row shows. */
    val ref: (Message) -> MessageRef,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
    /** The failed message is another one now: it is not the one on screen any more. */
    private val replaced: (MessageRef) -> Unit,
) {
    enum class State { IDLE, WAITING, FETCHING, FAILED, STOPPED }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val retrying = mutableSetOf<MessageRef>()
    private val paths = mutableMapOf<MessageRef, String>()
    private val views = mutableMapOf<MessageRef, MediaView>()
    private val photos = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private var closed = false

    /** What the jobs of these rows are tagged with: a job outlives its screen and must not hold the rows, and the screen with them. */
    private val token = Any()
    private val app = activity.applicationContext

    private var player: MediaPlayer? = null
    var playing: MessageRef? = null
        private set
    private var saving: Message? = null

    /**
     * Whether photos and voice are fetched when shown. Not in a message request: they wait for a tap
     * like any other file.
     */
    var automatic = true

    init {
        Fetches.rows = this
        // A download the owner tapped on the screen before this one may be waiting for a place.
        pump()
    }

    fun bind(row: View, message: Message) {
        val view = row.getTag(R.id.media) as? MediaView ?: MediaView(row, this).also { row.setTag(R.id.media, it) }
        view.bind(message)
    }

    fun attach(view: MediaView, old: MessageRef?, new: MessageRef) {
        if (old != null && views[old] === view) views.remove(old)
        views[new] = view
    }

    /** Messages are shown on a row by their ID, so a message refreshed is drawn at once. */
    fun redraw(of: MessageRef) {
        views[of]?.render()
    }

    fun path(message: Message): String = paths[ref(message)] ?: message.media?.path.orEmpty()

    fun state(of: MessageRef): State = Fetches.jobs[of]?.let { if (it.started) State.FETCHING else State.WAITING }
        ?: when (of) {
            in Fetches.failed -> State.FAILED
            in Fetches.stopped -> State.STOPPED
            else -> State.IDLE
        }

    fun counted(of: MessageRef) = Fetches.progress[of]

    fun retrying(of: MessageRef) = of in retrying

    /** What the rows on screen are: photos and voice are asked for, and what left the screen is let go. */
    fun sync(visible: List<Message>) {
        val ids = visible.map(ref).toSet()
        for (job in Fetches.jobs.values.filter { it.auto && it.by === token && it.ref !in ids }) cancel(job.ref, byOwner = false)
        // Nothing plays that is not on screen.
        if (playing != null && playing !in ids) stopPlayback()
        for (message in visible) {
            val media = message.media ?: continue
            if (automatic && media.kind in AUTOMATIC && path(message).isEmpty() && state(ref(message)) == State.IDLE) request(ref(message), true)
        }
        pump()
    }

    /** The owner asks for a file. */
    fun download(of: MessageRef) = request(of, false)

    private fun request(of: MessageRef, auto: Boolean) {
        if (closed || of in Fetches.jobs) return
        Fetches.failed.remove(of)
        Fetches.stopped.remove(of)
        Fetches.jobs[of] = Job(of, auto, token)
        redraw(of)
        pump()
    }

    fun pump() {
        for (job in Fetches.jobs.values.toList()) {
            if (Fetches.running >= MAX_FETCHES) return
            // One that waits for the automatic place lets a tapped one behind it use the other.
            if (job.auto && Fetches.automatic >= MAX_AUTOMATIC) continue
            if (!job.started && job.ref !in Fetches.ending) start(job)
        }
    }

    private fun start(job: Job) {
        job.started = true
        Fetches.running++
        if (job.auto) Fetches.automatic++
        val generation = Fetches.generation
        val of = job.ref
        Engine.call(app, { Engine.inbox(it).source(of.network).fetch(of.id) }) { result ->
            if (generation != Fetches.generation) return@call
            Fetches.running--
            if (job.auto) Fetches.automatic--
            Fetches.ending.remove(of)
            // The rows that are shown now: the ones that asked may be gone.
            val current = Fetches.rows
            // A job that was cancelled meanwhile is no longer the one of its message.
            if (Fetches.jobs[of] === job) {
                Fetches.jobs.remove(of)
                Fetches.progress.remove(of)
                // Here and not in the rows: they may be gone, and the next ones must not ask again.
                if (result.isFailure) Fetches.failed += of
                current?.landed(job, result)
            }
            current?.pump()
        }
        redraw(of)
    }

    private fun landed(job: Job, result: Result<String>) {
        result.onSuccess { paths[job.ref] = it }
        redraw(job.ref)
        // Only the owner's own tap is answered with a question; what the screen wanted waits for one.
        if (!job.auto) (result.exceptionOrNull() as? NeedsApproval)?.let { ask(job, it) }
    }

    private var question: AlertDialog? = null

    private fun ask(job: Job, needed: NeedsApproval) {
        if (closed || activity.isFinishing) return
        question?.dismiss()
        question = AlertDialog.Builder(activity)
            .setMessage(needed.message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.sx_file_download) { _, _ ->
                Engine.call(app, { Engine.inbox(it).source(job.ref.network).approve(job.ref.id) }) { result ->
                    if (!closed) result.fold({ download(job.ref) }, showError)
                }
            }
            .showThemed()
    }

    /** The owner stops a download, or the screen no longer needs it. */
    fun cancel(of: MessageRef, byOwner: Boolean) {
        val job = Fetches.jobs.remove(of) ?: return
        Fetches.progress.remove(of)
        if (job.started) {
            Fetches.ending += of
            Engine.call(app, { Engine.inbox(it).source(of.network).cancel(of.id) }) {}
        }
        if (byOwner) Fetches.stopped += of
        redraw(of)
    }

    /** The engine reports done/total; total is 0 while it does not know. */
    fun progress(of: MessageRef, status: String) {
        if (of !in Fetches.jobs) return
        val done = status.substringBefore('/').toLongOrNull() ?: return
        val total = status.substringAfter('/', "0").toLongOrNull() ?: 0
        Fetches.progress[of] = done to total
        redraw(of)
    }

    /** Sends a failed message again, once however often it is tapped. */
    fun retry(of: MessageRef) {
        if (closed || !retrying.add(of)) return
        showError(null)
        redraw(of)
        Engine.call(app, { Engine.inbox(it).source(of.network).retry(of.id) }) { result ->
            retrying -= of
            if (closed) return@call
            result.onFailure(showError)
            // The engine gives the resent message a new ID; one that kept its own is still the one on screen.
            result.onSuccess { if (it != of.id) replaced(of) }
            redraw(of)
            refresh()
        }
    }

    // Photos

    fun cached(path: String): Bitmap? = photos.get(path)

    /** Decodes at the size it is shown, off the main thread: never the full picture. */
    fun decode(path: String, done: (Bitmap?) -> Unit) {
        if (closed) return
        val target = (PHOTO_DP * activity.resources.displayMetrics.density).toInt()
        io.execute {
            val bitmap = runCatching { decodeScaled(activity, path, target) }.getOrNull()
            main.post {
                if (closed) return@post
                bitmap?.let { photos.put(path, it) }
                done(bitmap)
            }
        }
    }

    // Playing

    fun togglePlay(message: Message) {
        val was = playing
        stopPlayback()
        if (was == ref(message)) return
        val file = presentFile(message) ?: return
        val next = MediaPlayer()
        try {
            next.setOnPreparedListener { it.start() }
            next.setOnCompletionListener { if (player === it) stopPlayback() }
            next.setOnErrorListener { failing, _, _ ->
                if (player === failing) {
                    stopPlayback()
                    showError(IllegalStateException(activity.getString(R.string.thread_this_file_cannot_be_played)))
                }
                true
            }
            // The player closes it when it is released.
            next.setDataSource(Vault.open(activity, file).source())
            next.prepareAsync()
        } catch (e: Exception) {
            next.release()
            showError(IllegalStateException(activity.getString(R.string.thread_this_file_cannot_be_played)))
            return
        }
        player = next
        playing = ref(message)
        redraw(ref(message))
    }

    fun stopPlayback() {
        val was = playing
        player?.release()
        player = null
        playing = null
        was?.let(::redraw)
    }

    // Opening, sharing, saving: only on a tap by the owner

    private fun presentFile(message: Message): File? {
        val file = File(path(message))
        if (path(message).isEmpty() || !file.isFile) {
            showError(IllegalStateException(activity.getString(R.string.thread_this_file_is_no_longer)))
            return null
        }
        return file
    }

    /** The provider shows the receiving app the label, not the name the file is stored under. */
    private fun uri(message: Message): Uri? {
        val file = presentFile(message) ?: return null
        return try {
            VaultProvider.uri(activity, file, message.media?.name.orEmpty(), mimeOf(message))
        } catch (e: IllegalArgumentException) {
            showError(IllegalStateException(activity.getString(R.string.thread_this_file_cannot_be_handed)))
            null
        }
    }

    private fun mimeOf(message: Message) = message.media?.mime?.ifEmpty { null } ?: "application/octet-stream"

    fun open(message: Message) {
        val uri = uri(message) ?: return
        start(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeOf(message)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    fun share(message: Message) {
        val uri = uri(message) ?: return
        val send = Intent(Intent.ACTION_SEND).setType(mimeOf(message)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("", uri)
        start(Intent.createChooser(send, null))
    }

    fun save(message: Message) {
        presentFile(message) ?: return
        saving = message
        val create = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mimeOf(message))
            .putExtra(Intent.EXTRA_TITLE, safeFileName(message.media?.name.orEmpty()))
        start(create, REQUEST_SAVE)
    }

    private fun start(intent: Intent, request: Int = -1) {
        try {
            if (request >= 0) activity.startActivityForResult(intent, request) else activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            showError(IllegalStateException(activity.getString(R.string.thread_no_app_can_do_this)))
        }
    }

    /** The owner chose where to save: the file is copied there. */
    fun onResult(request: Int, result: Int, data: Intent?) {
        if (request != REQUEST_SAVE) return
        val message = saving ?: return
        saving = null
        val target = data?.data
        if (result != Activity.RESULT_OK || target == null || closed) return
        val from = File(path(message))
        io.execute {
            val saved = runCatching {
                activity.contentResolver.openOutputStream(target, "wt")!!.use { out -> Vault.open(activity, from).stream().use { it.copyTo(out) } }
            }
            main.post {
                if (closed) return@post
                if (saved.isSuccess) Toast.makeText(activity, activity.getString(R.string.thread_saved), Toast.LENGTH_SHORT).show()
                else showError(IllegalStateException(activity.getString(R.string.thread_the_file_could_not_be)))
            }
        }
    }

    /** What this screen asked for is let go: the next rows ask again for what they show. A tapped download goes on. */
    fun close() {
        for (job in Fetches.jobs.values.filter { it.auto && it.by === token }) cancel(job.ref, byOwner = false)
        closed = true
        question?.dismiss()
        if (Fetches.rows === this) Fetches.rows = null
        stopPlayback()
        io.shutdown()
        photos.evictAll()
        views.clear()
    }

    companion object {
        /** Photos and voice load when scrolled to; the rest wait for a tap. */
        val AUTOMATIC = setOf(MediaKind.PHOTO, MediaKind.VOICE)
    }
}

/** The part of a message row that shows its file. A row is reused for other messages. */
internal class MediaView(row: View, private val rows: MediaRows) {
    private val group = row.findViewById<View>(R.id.media)
    private val photo = row.findViewById<ImageView>(R.id.photo)
    private val name = row.findViewById<TextView>(R.id.media_name)
    private val status = row.findViewById<TextView>(R.id.media_status)
    private val progress = row.findViewById<ProgressBar>(R.id.media_progress)
    private val action = row.findViewById<Button>(R.id.media_action)
    private val cancel = row.findViewById<Button>(R.id.media_cancel)
    private val save = row.findViewById<Button>(R.id.media_save)
    private val share = row.findViewById<Button>(R.id.media_share)
    private val retry = row.findViewById<Button>(R.id.retry)

    private var message: Message? = null

    /** The path of the photo being decoded or shown, and the one that could not be. */
    private var requested: String? = null
    private var broken: String? = null

    fun bind(message: Message) {
        val old = this.message
        this.message = message
        val of = rows.ref(message)
        val before = old?.let(rows.ref)
        rows.attach(this, before, of)
        if (before != of) {
            photo.setImageDrawable(null)
            requested = null
            broken = null
        }
        render()
    }

    fun render() {
        val message = message ?: return
        val of = rows.ref(message)
        // A picture message that could not be downloaded is asked for again.
        val again = message.fromMe || of.network == NetworkKind.SMS.id
        retry.visibility = if (again && message.status == "failed") View.VISIBLE else View.GONE
        retry.isEnabled = !rows.retrying(of)
        retry.setOnClickListener { rows.retry(of) }

        val media = message.media
        group.visibility = if (media == null) View.GONE else View.VISIBLE
        if (media == null) return

        val context = group.context
        val path = rows.path(message)
        val present = path.isNotEmpty()
        val state = rows.state(of)
        val size = if (media.size > 0) Formatter.formatShortFileSize(context, media.size) else ""

        var label = if (media.kind == MediaKind.VOICE) "Voice message" else displayName(media.name)
        var note = if (media.kind == MediaKind.VOICE) duration(media.durationMS) else size
        var actionText: String? = null
        var onAction: () -> Unit = {}
        var onNote: (() -> Unit)? = null
        val showPhoto = media.kind == MediaKind.PHOTO && present

        if (present) {
            when (media.kind) {
                MediaKind.VOICE, MediaKind.AUDIO -> {
                    actionText = if (rows.playing == of) "Stop" else "Play"
                    onAction = { rows.togglePlay(message) }
                }
                MediaKind.PHOTO -> {}
                else -> {
                    actionText = "Open"
                    onAction = { rows.open(message) }
                }
            }
        } else {
            when (state) {
                MediaRows.State.FAILED -> {
                    note = "Unavailable. Tap to retry"
                    onNote = { rows.download(of) }
                }
                MediaRows.State.IDLE ->
                    if (media.kind !in MediaRows.AUTOMATIC || !rows.automatic) {
                        actionText = "Download"
                        onAction = { rows.download(of) }
                    }
                MediaRows.State.STOPPED -> {
                    actionText = "Download"
                    onAction = { rows.download(of) }
                }
                MediaRows.State.WAITING, MediaRows.State.FETCHING -> {}
            }
        }

        val busy = !present && (state == MediaRows.State.WAITING || state == MediaRows.State.FETCHING)
        val counted = rows.counted(of)?.takeIf { it.second > 0 }
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        // The engine reports a total of 0 until it knows it, and for encrypted files until done.
        progress.isIndeterminate = counted == null
        counted?.let { progress.progress = (it.first * 100 / it.second).coerceIn(0, 100).toInt() }
        if (busy) note = counted?.let { "${progress.progress}%" } ?: "Downloading"
        cancel.visibility = if (busy) View.VISIBLE else View.GONE
        cancel.setOnClickListener { rows.cancel(of, byOwner = true) }

        photo.visibility = View.GONE
        if (showPhoto) {
            showPhoto(message, path)
        } else if (media.kind == MediaKind.PHOTO && busy) {
            // Still coming: the room it will take is kept, empty.
            reservePhotoSpace(media)
        } else {
            freePhotoSpace()
        }
        // A photo is its own label, unless it cannot be shown.
        if (media.kind == MediaKind.PHOTO && broken != path) label = ""

        name.text = label
        name.visibility = if (label.isEmpty()) View.GONE else View.VISIBLE
        status.text = note
        status.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
        status.setOnClickListener(onNote?.let { tap -> View.OnClickListener { tap() } })
        status.isClickable = onNote != null
        action.visibility = if (actionText == null) View.GONE else View.VISIBLE
        action.text = actionText
        action.setOnClickListener { onAction() }
        // Only a file that is here can be saved or shared.
        save.visibility = if (present) View.VISIBLE else View.GONE
        share.visibility = if (present) View.VISIBLE else View.GONE
        save.setOnClickListener { rows.save(message) }
        share.setOnClickListener { rows.share(message) }
    }

    private fun showPhoto(message: Message, path: String) {
        if (broken == path) return
        if (requested != path) {
            requested = path
            val ready = rows.cached(path)
            if (ready != null) {
                photo.setImageBitmap(ready)
            } else {
                rows.decode(path) { bitmap ->
                    if (this.message?.let(rows.ref) != rows.ref(message) || requested != path) return@decode
                    if (bitmap == null) broken = path else photo.setImageBitmap(bitmap)
                    render()
                }
            }
        }
        if (photo.drawable != null) {
            freePhotoSpace()
            photo.visibility = View.VISIBLE
            photo.setOnClickListener { rows.open(message) }
        } else {
            // Waiting for the decode: keep the room it will take, empty, so that nothing below moves when it arrives.
            message.media?.let(::reservePhotoSpace)
        }
    }

    private fun reservePhotoSpace(media: Media) {
        val max = (PHOTO_DP * photo.resources.displayMetrics.density).toInt()
        val size = reservedPhotoSize(media.width, media.height, max) ?: return
        photo.layoutParams = photo.layoutParams.apply { width = size.first; height = size.second }
        photo.visibility = View.INVISIBLE
    }

    /** The photo is as big as its picture again, not as the room kept for it. */
    private fun freePhotoSpace() {
        val params = photo.layoutParams
        if (params.width != ViewGroup.LayoutParams.WRAP_CONTENT || params.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            photo.layoutParams = params.apply {
                width = ViewGroup.LayoutParams.WRAP_CONTENT
                height = ViewGroup.LayoutParams.WRAP_CONTENT
            }
        }
    }

    private fun duration(ms: Long): String =
        if (ms <= 0) "" else (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }
}

/**
 * The size, in pixels, a photo of a known size will be shown at once it is decoded: its own size, scaled down to fit
 * [maxPx] each way. Null when the size is not known. The row keeps this room while the picture is decoded, so the
 * messages below it do not move when it arrives.
 */
internal fun reservedPhotoSize(width: Int, height: Int, maxPx: Int): Pair<Int, Int>? {
    if (width <= 0 || height <= 0 || maxPx <= 0) return null
    val scale = minOf(1.0, maxPx.toDouble() / width, maxPx.toDouble() / height)
    return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
}

/** The picture at about the size it is shown: a power of two down from the file's own. */
private fun decodeScaled(context: Context, path: String, target: Int): Bitmap? = Vault.decode(context, path) { bounds ->
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= target && bounds.outHeight / (sample * 2) >= target) sample *= 2
    sample
}
