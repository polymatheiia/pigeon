package dev.quemachine.unifiedmessenger

import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

private const val TAIL_BYTES = 100_000L

/** engine.log, so that a release build can be checked without adb. */
class LogActivity : Screen<Unit>() {
    override val secure get() = true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.log)
    }

    // The file is read without the engine: it matters most when that fails to open.
    override fun onResume() {
        super.onResume()
        val file = File(Engine.dataDir(this), "engine.log")
        val view = findViewById<TextView>(R.id.log_text)
        val scroll = findViewById<ScrollView>(R.id.log_scroll)
        thread {
            val text = runCatching { tail(file) }.getOrElse { "No log: ${it.message}" }
            runOnUiThread {
                view.text = text
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    private fun tail(file: File): String = LogTail.read(file, TAIL_BYTES)

    override fun load(api: EngineApi, halted: String) {}

    override fun show(data: Unit) {}
}

/** The end of a log file as text. */
object LogTail {
    /** At most [max] bytes from the end, starting at a character: a cut in the middle of a UTF-8 character does not show as a broken one. */
    fun read(file: File, max: Long): String = RandomAccessFile(file, "r").use {
        var from = maxOf(0, it.length() - max)
        it.seek(from)
        val bytes = ByteArray((it.length() - from).toInt())
        it.readFully(bytes)
        // A continuation byte is 10xxxxxx: skip the rest of a character whose start was cut off.
        var skip = 0
        if (from > 0) while (skip < bytes.size && skip < 3 && (bytes[skip].toInt() and 0xC0) == 0x80) skip++
        String(bytes, skip, bytes.size - skip, Charsets.UTF_8)
    }
}
