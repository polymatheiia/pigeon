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
abstract class Screen<T> : Activity() {
    /** Why the engine stopped, as of the last load, or "". */
    protected var halted = ""
        private set

    private val listener: (String) -> Unit = { onEvent(JSONObject(it)) }

    /** Runs in the background. */
    protected abstract fun load(api: EngineApi, halted: String): T

    protected abstract fun show(data: T)

    protected open fun onEvent(event: JSONObject) = refresh()

    protected fun content(layout: Int) {
        setContentView(layout)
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

    protected fun refresh() = Engine.read(this, { api ->
        val code = api.halted()
        code to load(api, code)
    }) { result ->
        if (isDestroyed) return@read
        result.fold({ (code, data) ->
            halted = code
            findViewById<TextView?>(R.id.halt)?.run {
                text = "Stopped: $code. Nothing more is sent to Messenger."
                visibility = if (code == "") View.GONE else View.VISIBLE
            }
            show(data)
        }, ::showError)
    }

    protected fun showError(error: Throwable?) {
        findViewById<TextView?>(R.id.error)?.run {
            text = error?.let { it.message ?: it.toString() } ?: ""
            visibility = if (error == null) View.GONE else View.VISIBLE
        }
    }
}
