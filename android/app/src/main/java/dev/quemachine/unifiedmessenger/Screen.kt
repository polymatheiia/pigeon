package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.widget.TextView
import org.json.JSONObject

/**
 * A screen that shows engine state: it reloads when the engine says something
 * changed, and shows why when the engine is halted.
 */
abstract class Screen<T> : ThemedActivity() {
    /** Why the engine stopped, as of the last load, or "". */
    protected var halted = ""
        private set

    private val listener: (String) -> Unit = { onEvent(JSONObject(it)) }

    /** The network whose stop this screen shows and obeys. */
    protected open val network: String get() = "messenger"

    /** Runs in the background. A screen is given the inbox, not the engine behind it. */
    protected abstract fun load(inbox: Inbox, halted: String): T

    protected abstract fun show(data: T)

    /** A download's progress changes nothing a screen loads; only the thread, which shows it, takes it. */
    protected open fun onEvent(event: JSONObject) {
        if (event.optString("type") != "progress") refresh()
    }

    protected fun content(view: View) {
        setContentView(view)
        fitSystemBars()
    }

    protected fun content(layout: Int) {
        setContentView(layout)
        fitSystemBars()
    }

    private fun fitSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            findViewById<View>(android.R.id.content).setOnApplyWindowInsetsListener { view, insets ->
                val used = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(used.left, used.top, used.right, used.bottom)
                WindowInsets.CONSUMED
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Engine.listen(listener)
        refresh()
    }

    override fun onPause() {
        Engine.unlisten(listener)
        super.onPause()
    }

    private var refreshing = false
    private var refreshAgain = false

    /**
     * Loads and shows the screen. A burst of events makes one load and one more after it, not one load each: the
     * loads share one thread, and a queue of them would hold the halt banner back behind all the others.
     */
    protected fun refresh() {
        if (refreshing) {
            refreshAgain = true
            return
        }
        refreshing = true
        startLoad()
    }

    private fun startLoad() = Engine.read(this, { api ->
        val inbox = Engine.inbox(api)
        val source = inbox.source(network)
        val code = source.state().stopped
        Triple(code, source.label, load(inbox, code))
    }) { result ->
        refreshing = false
        if (isDestroyed) return@read
        result.fold({ (code, label, data) ->
            halted = code
            findViewById<TextView?>(R.id.halt)?.run {
                text = Halts.banner(code, label)
                visibility = if (code == "") View.GONE else View.VISIBLE
            }
            show(data)
        }, ::showError)
        if (refreshAgain) {
            refreshAgain = false
            refresh()
        }
    }

    protected fun showError(error: Throwable?) {
        findViewById<TextView?>(R.id.error)?.run {
            text = error?.let(Halts::error) ?: ""
            visibility = if (error == null) View.GONE else View.VISIBLE
        }
    }
}
