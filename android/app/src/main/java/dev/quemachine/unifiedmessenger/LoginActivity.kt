package dev.quemachine.unifiedmessenger

import android.os.Bundle
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.json.JSONObject

private const val FLOW = "facebook"

/**
 * Opened only when the owner asks. No call here has a timeout of its own:
 * giving up on a login step halts the engine.
 */
class LoginActivity : Screen<Unit>() {
    private lateinit var container: FrameLayout
    private var web: WebView? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.login)
        container = findViewById(R.id.login_container)

        val pending = Engine.pendingStep
        if (pending != null) {
            showStep(pending)
        } else {
            LoginWeb.wipe(null)
            step { it.startLogin(FLOW) }
        }
    }

    override fun onDestroy() {
        closeWeb()
        super.onDestroy()
    }

    override fun load(api: EngineApi, halted: String) {}

    override fun show(data: Unit) {
        if (halted == "") return
        Engine.pendingStep = null
        closeWeb()
        container.removeAllViews()
        showProgress(null)
    }

    /** Makes one login call and shows the step it returns. */
    private fun step(call: (EngineApi) -> String) {
        showError(null)
        showProgress("Working…")
        Engine.call(this, { parseStep(call(it)) }) { result ->
            // Kept even if the screen is gone by now.
            result.onSuccess { Engine.pendingStep = it.takeIf { step -> step.type == "user_input" } }
            if (isDestroyed) return@call
            showProgress(null)
            result.fold(::showStep) {
                showError(it)
                // A refused answer leaves the login where it was.
                Engine.pendingStep?.let(::showStep)
            }
            refresh()
        }
    }

    private fun showStep(step: Step) {
        container.removeAllViews()
        when (step.type) {
            "cookies" -> showWeb(step)
            "user_input" -> container.addView(
                stepForm(this, step) { input -> step { it.submitInput(JSONObject(input).toString()) } },
            )
            "complete" -> finish()
            else -> showError(IllegalStateException("unsupported login step ${step.type}"))
        }
    }

    private fun showWeb(step: Step) {
        val view = WebView(this)
        web = view
        container.addView(view)
        LoginWeb.start(view, step, Mobile.clientHints()) { cookies ->
            view.visibility = View.GONE
            step { api ->
                try {
                    api.submitCookies(JSONObject(cookies).toString(), step.userAgent)
                } finally {
                    runOnUiThread { closeWeb() }
                }
            }
        }
    }

    /** No plaintext copy of the session stays behind. */
    private fun closeWeb() {
        val view = web ?: return
        web = null
        view.clearCache(true)
        container.removeView(view)
        view.destroy()
        LoginWeb.wipeAfterDestroy()
    }

    private fun showProgress(text: String?) {
        findViewById<TextView>(R.id.progress).apply {
            this.text = text
            visibility = if (text == null) View.GONE else View.VISIBLE
        }
    }
}
