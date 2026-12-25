package dev.polymatheiia.pigeon

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * What the two screens of a Matrix account share: a column that is built anew for each step, and one thread for the
 * calls that ask the server. They show passwords, keys and emoji, so they stay out of screenshots.
 */
abstract class MatrixScreen : ThemedActivity() {
    override val secure get() = true

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "matrix-screen").apply { isDaemon = true } }
    private lateinit var column: LinearLayout
    private lateinit var status: TextView
    private lateinit var steps: LinearLayout
    internal lateinit var kit: SettingsKit

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        kit = SettingsKit(this)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = kit.px(R.dimen.space_l)
            setPadding(side, side, side, side)
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(column)
        })
        status = kit.note(column, R.id.matrix_status)
        steps = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(steps)
    }

    /** Puts a new step in place of the one shown. */
    internal fun step(build: (LinearLayout) -> Unit) {
        steps.removeAllViews()
        build(steps)
    }

    internal fun say(message: String) {
        status.text = message
    }

    /** Runs [call] off the main thread, then [done] on it. A failure is said, and [failed] runs in place of [done]. */
    internal fun <T> work(call: () -> T, failed: () -> Unit = {}, done: (T) -> Unit) {
        say(getString(R.string.matrix_working))
        worker.execute {
            val result = runCatching(call)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    { say(""); done(it) },
                    {
                        say(getString(R.string.matrix_failed, it.message ?: it.javaClass.simpleName))
                        failed()
                    },
                )
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
