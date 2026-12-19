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

    private fun tail(file: File): String = RandomAccessFile(file, "r").use {
        it.seek(maxOf(0, it.length() - TAIL_BYTES))
        val bytes = ByteArray((it.length() - it.filePointer).toInt())
        it.readFully(bytes)
        bytes.toString(Charsets.UTF_8)
    }

    override fun load(api: EngineApi, halted: String) {}

    override fun show(data: Unit) {}
}
