package dev.polymatheiia.pigeon

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Shorter than this is a slip of the finger, not a message. */
const val MIN_RECORDING_MS = 1000L

/**
 * A recording to send. It is in a file without a name, which is gone once this is closed; [seal] writes the
 * encrypted file that is sent.
 */
class Recorded internal constructor(private val sound: ParcelFileDescriptor, val durationMS: Long) : Closeable {
    /** The sealed file, for the caller to delete, and closes this. It reads and writes files: not for the main thread. */
    fun seal(context: Context): File = use {
        val target = Captures.create(context)
        try {
            Os.lseek(sound.fileDescriptor, 0, OsConstants.SEEK_SET)
            Vault.write(context, target) { FileInputStream(sound.fileDescriptor).copyTo(it, 64 * 1024) }
            target
        } catch (e: Exception) {
            Captures.drop(target)
            throw IllegalStateException("The recording cannot be read")
        }
    }

    override fun close() = sound.close()
}

/**
 * Records a voice message, as AAC in an MP4 file or, for a chat that takes only that,
 * as Opus in an Ogg file. Main thread only.
 * The recorder can only write plainly, so it writes into a file that has lost its name before the first sound: nothing
 * else can open it, and the system frees it however the recording ends, a crash included.
 * Whatever the way out of a recording, the microphone is released and nothing is left
 * but what stop returns.
 */
class Recorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: ParcelFileDescriptor? = null
    private var startedAt = 0L

    val recording get() = recorder != null

    /** How long it has been going, in ms. */
    fun elapsed() = if (recording) SystemClock.elapsedRealtime() - startedAt else 0L

    /** Throws with a message for the screen when the microphone cannot be used. */
    fun start(format: VoiceFormat = VoiceFormat.M4A) {
        check(recorder == null) { "Already recording" }
        val target = try {
            nameless()
        } catch (e: IOException) {
            throw IllegalStateException("There is no room to record")
        }
        @Suppress("DEPRECATION")
        val next = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            next.setAudioSource(MediaRecorder.AudioSource.MIC)
            when (format) {
                VoiceFormat.M4A -> {
                    next.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    next.setAudioSamplingRate(44100)
                    next.setAudioEncodingBitRate(64000)
                }
                VoiceFormat.OGG_OPUS -> {
                    next.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                    next.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                    next.setAudioSamplingRate(48000)
                    next.setAudioEncodingBitRate(32000)
                }
            }
            next.setAudioChannels(1)
            next.setOutputFile(target.fileDescriptor)
            next.prepare()
            next.start()
        } catch (e: Exception) {
            next.release()
            target.close()
            throw IllegalStateException("The microphone cannot be used")
        }
        recorder = next
        file = target
        startedAt = SystemClock.elapsedRealtime()
    }

    /** The recording, or null when it was too short to be one: that leaves nothing. */
    fun stop(): Recorded? {
        val active = recorder ?: return null
        val target = file ?: return null
        val timed = elapsed()
        recorder = null
        file = null
        val ok = try {
            active.stop()
            true
        } catch (e: RuntimeException) {
            // Nothing was recorded.
            false
        } finally {
            active.release()
        }
        if (!ok || timed < MIN_RECORDING_MS || target.statSize <= 0L) {
            target.close()
            return null
        }
        return Recorded(target, lengthOf(target) ?: timed)
    }

    /** The recording is thrown away. */
    fun cancel() {
        val active = recorder ?: return
        val target = file
        recorder = null
        file = null
        try {
            active.stop()
        } catch (e: RuntimeException) {
            // Nothing was recorded: nothing to stop.
        } finally {
            active.release()
        }
        target?.close()
    }

    private fun nameless(): ParcelFileDescriptor {
        val file = File.createTempFile("voice", ".tmp", Captures.dir(context).apply { mkdirs() })
        try {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE)
        } finally {
            file.delete()
        }
    }

    private fun lengthOf(file: ParcelFileDescriptor): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.fileDescriptor)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } catch (e: RuntimeException) {
            null
        } finally {
            retriever.release()
        }
    }
}
