package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.json.JSONObject
import java.io.IOException

private const val NETWORK = "network"

/** The login flow of each network that logs in with cookies. */
private fun flowOf(network: String) = when (network) {
    "instagram" -> "instagram"
    else -> "facebook"
}

/**
 * Opened only when the owner asks. No call here has a timeout of its own:
 * giving up on a login step halts the engine.
 */
class LoginActivity : Screen<Unit>() {
    override val secure get() = true

    companion object {
        /** Who may send a login from a computer. Tests stand in for adb. */
        var allowSender: (Int) -> Boolean = ::isAdb

        /** The login of a network: Messenger's when none is named. */
        fun intent(context: Context, network: String): Intent =
            Intent(context, LoginActivity::class.java).putExtra(NETWORK, network)
    }

    /** The network that is logged in to. Its engine takes the steps, and its stop is the one shown. */
    override val network get() = intent.getStringExtra(NETWORK) ?: "messenger"

    private lateinit var container: FrameLayout
    /** The socket a computer may send to while its code is on screen, and the step it answers. */
    private var computer: ComputerLogin? = null
    private var computerStep: Step? = null
    private var web: WebView? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.login)
        container = findViewById(R.id.login_container)

        val pending = LoginProgress.pendingStepFor(network)
        if (pending != null) {
            showStep(pending)
        } else {
            LoginWeb.wipe(null)
            step { it.startLogin(flowOf(network)) }
        }
    }

    override fun onPause() {
        val step = computerStep
        if (step != null) showChoice(step)
        super.onPause()
    }

    override fun onDestroy() {
        stopComputer()
        closeWeb()
        super.onDestroy()
    }

    override fun load(inbox: Inbox, halted: String) {}

    override fun show(data: Unit) {
        if (halted == "") return
        LoginProgress.pendingStepFor(network, null)
        stopComputer()
        closeWeb()
        container.removeAllViews()
        showProgress(null)
    }

    /** Makes one login call and shows the step it returns. */
    private fun step(call: (EngineLogin) -> String) {
        showError(null)
        showProgress(getString(R.string.thread_working))
        Engine.callFor(this, network, { parseStep(call(it)) }) { result ->
            // Kept even if the screen is gone by now.
            result.onSuccess { LoginProgress.pendingStepFor(network, it.takeIf { step -> step.type == "user_input" }) }
            if (isDestroyed) return@callFor
            showProgress(null)
            result.fold(::showStep) {
                showError(it)
                // A refused answer leaves the login where it was.
                LoginProgress.pendingStepFor(network)?.let(::showStep)
            }
            refresh()
        }
    }

    private fun showStep(step: Step) {
        container.removeAllViews()
        when (step.type) {
            // Nothing contacts Meta before the owner chooses how to log in.
            "cookies" -> showChoice(step)
            "user_input" -> container.addView(
                stepForm(this, step) { input -> step { it.submitInput(JSONObject(input).toString()) } },
            )
            "complete" -> finish()
            else -> showError(IllegalStateException("unsupported login step ${step.type}"))
        }
    }

    private fun showChoice(step: Step) {
        stopComputer()
        show(
            button(getString(R.string.thread_from_a_computer)) { showCode(step) },
            button(getString(R.string.thread_in_this_app)) { showWeb(step) },
        )
    }

    private fun showCode(step: Step) {
        showError(null)
        lateinit var login: ComputerLogin
        login = ComputerLogin(step.cookies.filter { it.required }.map { it.id }, allowSender) { result ->
            // It may arrive after the screen stopped waiting for it.
            runOnUiThread { if (computer === login) receive(step, result) }
        }
        try {
            login.start()
        } catch (e: IOException) {
            login.close()
            showError(e)
            return
        }
        computer = login
        computerStep = step
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        show(
            Ui.label(this, getString(R.string.thread_on_the_computer_run_and, sender)),
            Ui.code(this, R.id.login_code, login.code),
            // The engine halts on a login it cannot try, until the app restarts.
            Ui.label(this, getString(R.string.thread_the_phone_must_be_online)),
            button(getString(R.string.action_cancel)) { showChoice(step) },
            // Cancel is not the screen's main action.
            firstIsPrimary = false,
        )
    }

    /** The command that sends this network's cookies. */
    private val sender get() = if (network == "instagram") "scripts/send-login.py --site instagram" else "scripts/send-login.py"

    private fun receive(step: Step, result: Result<Map<String, String>>) {
        result.fold(
            { cookies ->
                stopComputer()
                container.removeAllViews()
                step { it.submitCookies(JSONObject(cookies).toString(), step.userAgent) }
            },
            {
                showChoice(step)
                showError(it)
            },
        )
    }

    private fun stopComputer() {
        computer?.close()
        computer = null
        computerStep = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun show(vararg views: View, firstIsPrimary: Boolean = true) {
        container.removeAllViews()
        container.addView(Ui.form(this, views.toList(), firstIsPrimary))
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun showWeb(step: Step) {
        showError(null)
        container.removeAllViews()
        val view = WebView(this)
        web = view
        container.addView(view)
        LoginWeb.start(view, step, Mobile.clientHints()) { cookies ->
            view.visibility = View.GONE
            // Posted: this runs inside a callback of the view being destroyed.
            container.post {
                closeWeb()
                step { it.submitCookies(JSONObject(cookies).toString(), step.userAgent) }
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
