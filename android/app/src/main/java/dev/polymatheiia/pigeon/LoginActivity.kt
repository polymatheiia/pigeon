package dev.polymatheiia.pigeon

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
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONObject
import java.io.IOException

private const val NETWORK = "network"

/** The login flow of each network that logs in with cookies. */
private fun flowOf(network: String) = when (network) {
    "instagram" -> "instagram"
    else -> "facebook"
}

/** Steps of this screen, beside the engine's: the owner checks the account first, or a login changes nothing. */
private const val CHECK = "check"
private const val STOPPED = "stopped"
private fun ownStep(type: String) = Step(type, "", "", "", "", emptyList(), emptyList())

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
    /** The step that asked for cookies, for another try when they were refused. */
    private var cookieStep: Step? = null
    private var web: WebView? = null

    /** The stop that the login on screen is to end, or "": that one does not take the login away. */
    @Volatile private var endsStop = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.login)
        container = findViewById(R.id.login_container)
        findViewById<TextView>(R.id.screen_title).text = getString(R.string.log_in_to, networkLabel(network))

        val pending = LoginProgress.pendingStepFor(network)
        if (pending != null) {
            showStep(pending)
        } else {
            LoginWeb.wipe(null)
            begin()
        }
    }

    /** Starts the login, or the one that ends the network's stop; [checked]: the owner said the account was checked. */
    private fun begin(checked: Boolean = false) = take { api ->
        val stop = api.halted()
        val needs = LoginAgain.after(stop, api.reconnectable())
        when {
            stop == "" -> parseStep(api.startLogin(flowOf(network)))
            needs == LoginAgain.NO -> ownStep(STOPPED)
            needs == LoginAgain.CHECK && !checked -> { endsStop = stop; ownStep(CHECK) }
            else -> { endsStop = stop; parseStep(api.logInAgain(CHECKED_ACCOUNT, flowOf(network))) }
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
        if (halted == "" || halted == endsStop) return
        LoginProgress.pendingStepFor(network, null)
        stopComputer()
        closeWeb()
        container.removeAllViews()
        showProgress(null)
    }

    /** Makes one login call and shows the step it returns. */
    private fun step(call: (EngineLogin) -> String) = take { parseStep(call(it)) }

    private fun take(call: (EngineLogin) -> Step) {
        showError(null)
        showProgress(getString(R.string.thread_working))
        Engine.callFor(this, network, call) { result ->
            // Kept even if the screen is gone by now.
            result.onSuccess { LoginProgress.pendingStepFor(network, it.takeIf { step -> step.type == "user_input" }) }
            if (isDestroyed) return@callFor
            showProgress(null)
            result.fold(::showStep) {
                showError(it)
                val cookies = cookieStep
                if (EngineFault.otherAccount(it) && cookies != null) showChoice(cookies)
                // A refused answer leaves the login where it was.
                LoginProgress.pendingStepFor(network)?.let(::showStep)
            }
            refresh()
        }
    }

    private fun showStep(step: Step) {
        container.removeAllViews()
        // The network took the cookies: the stop is over, and the same one coming again is a new one.
        if (step.type == "user_input") endsStop = ""
        when (step.type) {
            // Nothing contacts Meta before the owner chooses how to log in.
            "cookies" -> {
                cookieStep = step
                showChoice(step)
            }
            CHECK -> show(
                Ui.label(this, getString(R.string.login_check_first)),
                button(getString(R.string.login_checked)) { begin(checked = true) },
            )
            // The banner says why.
            STOPPED -> {}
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
