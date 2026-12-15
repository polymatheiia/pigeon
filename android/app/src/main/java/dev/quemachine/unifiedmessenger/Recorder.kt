package dev.quemachine.unifiedmessenger

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import java.io.File

/** Shorter than this is a slip of the finger, not a message. */
const val MIN_RECORDING_MS = 1000L

/** A recording to send. The caller deletes the file once it is sent. */
class Recorded(val file: File, val durationMS: Long)

/**
 * Records a voice message in the capture directory, as AAC in an MP4 file or, for a chat that takes only that,
 * as Opus in an Ogg file. Main thread only.
 * Whatever the way out of a recording, the microphone is released and nothing is left
 * but what stop returns.
 */
class Recorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    val recording get() = recorder != null

    /** How long it has been going, in ms. */
    fun elapsed() = if (recording) SystemClock.elapsedRealtime() - startedAt else 0L

    /** Throws with a message for the screen when the microphone cannot be used. */
    fun start(format: VoiceFormat = VoiceFormat.M4A) {
        check(recorder == null) { "Already recording" }
        val target = Captures.create(context)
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
            next.setOutputFile(target.path)
            next.prepare()
            next.start()
        } catch (e: Exception) {
            next.release()
            Captures.drop(target)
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
        if (!ok || timed < MIN_RECORDING_MS || target.length() == 0L) {
            Captures.drop(target)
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
        target?.let(Captures::drop)
    }

    private fun lengthOf(file: File): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } catch (e: RuntimeException) {
            null
        } finally {
            retriever.release()
        }
    }
}
