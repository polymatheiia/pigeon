package dev.polymatheiia.pigeon

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.widget.TextView
import java.io.File

/**
 * What a thread sends besides text: a picked photo, video or file, a picture from the camera, a voice recording.
 * It owns the picker, the camera file, the microphone and the recording clock; the screen says where a send goes and
 * whether the chat can be sent to.
 */
internal class ThreadAttachments(
    private val screen: Activity,
    private val key: ChatKey,
    /** Where a send goes: the chip of a person's thread, else the chat itself. */
    private val to: () -> ChatKey,
    private val sendSource: (EngineApi, ChatKey) -> Source,
    private val canSend: () -> Boolean,
    private val voice: () -> VoiceFormat,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
    /** The chip is kept on screen while the chosen network cannot be sent to, so that it can be moved off it. */
    private val canRetarget: () -> Boolean,
) {
    private val recorder = Recorder(screen)
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val seconds = recorder.elapsed() / 1000
            screen.findViewById<TextView>(R.id.recording_time).text = "Recording %d:%02d".format(seconds / 60, seconds % 60)
            main.postDelayed(this, 250)
        }
    }

    /** The file the camera app is filling. */
    private var camera: File? = null

    /** A picker, the camera or a permission dialog is open. */
    private var asking = false

    /** What the recording that is going on is made as, whatever the chat says by the time it ends. */
    private var recordingAs = VoiceFormat.M4A

    /** And where it goes, whatever the chip says by then. Null while nothing is recorded. */
    var recordingFor: ChatKey? = null
        private set
        get() = field.takeIf { recorder.recording }

    fun bind(state: Bundle?) {
        // What the camera was told to write must be kept before the old copies go.
        camera = state?.getString(CAMERA)?.let { Captures.hold(screen, File(it)) }
        Captures.sweep(screen)
        screen.findViewById<View>(R.id.attach).setOnClickListener { chooseAttachment() }
        screen.findViewById<View>(R.id.mic).setOnClickListener { startRecording() }
        screen.findViewById<View>(R.id.record_stop).setOnClickListener { finishRecording() }
        screen.findViewById<View>(R.id.record_cancel).setOnClickListener { discardRecording() }
        updateControls()
    }

    fun save(outState: Bundle) {
        camera?.let { outState.putString(CAMERA, it.path) }
    }

    /** Whether the result was one of ours. */
    fun onResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        when (requestCode) {
            REQUEST_GALLERY, REQUEST_FILE -> {
                asking = false
                updateControls()
                // A cancelled picker has no item.
                val uri = data?.data?.takeIf { resultCode == Activity.RESULT_OK }
                if (uri != null) sendUri(uri, asFile = requestCode == REQUEST_FILE)
            }
            REQUEST_CAMERA -> {
                asking = false
                updateControls()
                val taken = camera ?: return true
                camera = null
                if (resultCode == Activity.RESULT_OK) sendCamera(taken) else Captures.drop(taken)
            }
            else -> return false
        }
        return true
    }

    fun onPermission(requestCode: Int, results: IntArray) {
        if (requestCode != REQUEST_MIC) return
        asking = false
        updateControls()
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else showError(IllegalStateException(screen.getString(R.string.thread_microphone_access_is_needed_to)))
    }

    /** The microphone is not kept while the screen is away. */
    fun stop() = discardRecording()

    fun updateComposer() {
        val recording = recorder.recording
        screen.findViewById<View>(R.id.send_box).visibility = if ((canSend() || canRetarget()) && !recording) View.VISIBLE else View.GONE
        screen.findViewById<View>(R.id.composer_row).visibility = if (canSend()) View.VISIBLE else View.GONE
        screen.findViewById<View>(R.id.recording_box).visibility = if (canSend() && recording) View.VISIBLE else View.GONE
    }

    /** Nothing is recorded for a chat that cannot be sent to. */
    fun discardIfCannotSend() {
        if (!canSend()) discardRecording()
    }

    /** Nothing new is started while a file is prepared or sent, or something is open. */
    fun updateControls() {
        val free = !asking && key !in Sending
        screen.findViewById<View>(R.id.attach).isEnabled = free
        screen.findViewById<View>(R.id.mic).isEnabled = free
    }

    /** True once for the one who gets to send; the second of two taps in one frame finds it taken. */
    private fun claim(): Boolean {
        if (!Sending.claim(key)) return false
        updateControls()
        return true
    }

    private fun release() {
        Sending.release(key)
        if (!screen.isDestroyed) updateControls()
    }

    private fun chooseAttachment() {
        if (asking || key in Sending) return
        AlertDialog.Builder(screen)
            .setItems(arrayOf(screen.getString(R.string.thread_photo_or_video), screen.getString(R.string.thread_file), screen.getString(R.string.thread_camera))) { _, which ->
                when (which) {
                    0 -> launch(gallery(), REQUEST_GALLERY)
                    1 -> launch(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                        REQUEST_FILE,
                    )
                    else -> takePicture()
                }
            }
            .showThemed()
    }

    /** Android's own pickers: no storage permission. */
    private fun gallery(): Intent =
        if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))

    private fun launch(intent: Intent, request: Int): Boolean {
        showError(null)
        asking = true
        updateControls()
        try {
            @Suppress("DEPRECATION")
            screen.startActivityForResult(intent, request)
            return true
        } catch (e: ActivityNotFoundException) {
            asking = false
            updateControls()
            showError(IllegalStateException(screen.getString(R.string.thread_no_app_can_do_this)))
            return false
        }
    }

    /** The camera app writes into a file of ours: no CAMERA permission is needed for that. */
    private fun takePicture() {
        camera?.let(Captures::drop)
        // The extension tells the provider, and so whoever reads it, that this is a picture.
        val file = Captures.create(screen, ".jpg")
        val uri = VaultProvider.uri(screen, file, file.name, "")
        camera = file
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("", uri)
        if (!launch(intent, REQUEST_CAMERA)) {
            camera = null
            Captures.drop(file)
        }
    }

    private fun sendCamera(file: File) {
        if (!claim()) return Captures.drop(file)
        showError(null)
        val uri = VaultProvider.uri(screen, file, file.name, "")
        deliver(file) { limit -> prepare(screen.applicationContext, uri, asFile = false, maxBytes = limit) }
    }

    /** Sends what the owner picked, once however often it is asked for. */
    fun sendUri(uri: Uri, asFile: Boolean) {
        if (!claim()) return
        showError(null)
        deliver(null) { limit -> prepare(screen.applicationContext, uri, asFile, limit) }
    }

    /**
     * Prepares and sends in the background, then deletes every copy made, whether the send
     * worked or not. Nothing is tried again: a failure is shown and the owner decides.
     */
    private fun deliver(also: File?, to: ChatKey = to(), prepared: (Long) -> Prepared) {
        Engine.call(screen, { api ->
            val source = sendSource(api, to)
            var made: Prepared? = null
            try {
                val file = prepared(source.maxFileBytes).also { made = it }
                // What the camera wrote is plain: it does not wait for the send.
                also?.let(Captures::drop)
                source.sendFile(to.id, file.path, file.kind, file.mime, file.name, file.width, file.height, file.durationMS)
                    .also { Engine.inbox(api).sent(to) }
            } finally {
                made?.let { Captures.drop(File(it.path)) }
                also?.let(Captures::drop)
            }
        }) { result ->
            release()
            result.onFailure { showError(it) }
            refresh()
        }
    }

    private fun startRecording() {
        if (recorder.recording || asking || key in Sending || !canSend()) return
        if (screen.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Asked for now, at the first use: never at startup.
            asking = true
            updateControls()
            screen.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        showError(null)
        try {
            recorder.start(voice())
            recordingAs = voice()
            recordingFor = to()
        } catch (e: IllegalStateException) {
            showError(e)
            return
        }
        updateComposer()
        main.post(tick)
    }

    private fun finishRecording() {
        val destination = recordingFor ?: return
        if (!claim()) return
        main.removeCallbacks(tick)
        val recorded = recorder.stop()
        updateComposer()
        if (recorded == null) {
            release()
            showError(IllegalStateException(screen.getString(R.string.thread_recording_too_short)))
            return
        }
        showError(null)
        deliver(null, destination) {
            Prepared(recorded.seal(screen.applicationContext).path, MediaKind.VOICE, recordingAs.mime, recordingAs.fileName, durationMS = recorded.durationMS)
        }
    }

    private fun discardRecording() {
        main.removeCallbacks(tick)
        if (!recorder.recording) return
        recorder.cancel()
        updateComposer()
    }

    companion object {
        private const val CAMERA = "camera"
        private const val REQUEST_GALLERY = 4101
        private const val REQUEST_FILE = 4102
        private const val REQUEST_CAMERA = 4103
        private const val REQUEST_MIC = 4104
    }
}
