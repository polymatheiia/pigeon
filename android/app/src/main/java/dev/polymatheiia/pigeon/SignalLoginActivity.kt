package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/** Whether the account is linked and running, and what a login needs to end its stop. */
class SignalLogin(val linked: Boolean, val again: LoginAgain, val stopped: Boolean)

/**
 * Links Signal by a QR code that this screen shows and the phone with Signal scans. Opened only when the owner asks,
 * and nothing reaches Signal before the tap that asks for the code.
 *
 * Unlike the screens that show the other logins' codes, it is sealed by the owner's switch and not always: with Signal
 * on this same phone, the code has to reach a second screen.
 */
class SignalLoginActivity : Screen<SignalLogin>() {
    companion object {
        fun intent(context: Context): Intent = Intent(context, SignalLoginActivity::class.java)
    }

    override val network get() = NetworkKind.SIGNAL.id
    private lateinit var container: FrameLayout

    private var login = SignalLogin(linked = false, again = LoginAgain.NO, stopped = false)

    /** The owner said that the account was checked. */
    private var checked = false

    /** The code on screen, replaced in place by the next. */
    private var picture: ImageView? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.signal_login)
        container = findViewById(R.id.login_container)
        SignalLink.listener = ::render
        render(SignalLink.state)
    }

    override fun onDestroy() {
        // Only a screen that is left: one that is built again goes on with the same code.
        if (isFinishing) {
            SignalLink.listener = {}
            SignalLink.cancel(applicationContext)
            // And the next time starts from the beginning.
            SignalLink.clear()
        }
        super.onDestroy()
    }

    override fun load(inbox: Inbox, halted: String): SignalLogin {
        val account = Engine.engineOf(inbox, network)
        val again = LoginAgain.after(halted, account.reconnectable())
        return SignalLogin(account.loggedIn() && again == LoginAgain.NO, again, halted != "")
    }

    override fun show(data: SignalLogin) {
        val changed = login.again != data.again || login.stopped != data.stopped
        login = data
        if (data.linked && !SignalLink.running) finish()
        else if (changed && SignalLink.state is SignalLinking.Idle) render(SignalLinking.Idle)
    }

    private fun render(state: SignalLinking) {
        // The code is scanned from another screen: this one must not go dark meanwhile.
        if (SignalLink.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (state !is SignalLinking.Code) picture = null
        showProgress(if (state is SignalLinking.Starting) getString(R.string.signal_getting_code) else null)
        when (state) {
            SignalLinking.Idle -> showStart()
            SignalLinking.Starting -> container.removeAllViews()
            is SignalLinking.Code -> showCode(state.png)
            SignalLinking.Done -> {
                SignalLink.clear()
                finish()
            }
            is SignalLinking.Failed -> showFailure(state)
        }
    }

    private fun showStart() {
        when {
            login.again == LoginAgain.CHECK && !checked -> show(
                Ui.label(this, getString(R.string.login_check_first)),
                button(R.string.login_checked) { checked = true; showStart() },
            )
            // The banner says why, and Accounts has the way out.
            login.stopped && login.again == LoginAgain.NO -> container.removeAllViews()
            else -> show(
                Ui.label(this, getString(R.string.signal_second_screen)),
                Ui.label(this, getString(R.string.signal_same_phone)),
                Ui.label(this, getString(R.string.signal_risk)),
                button(R.string.signal_show_code) {
                    // What the engine says now, not what the last load said.
                    Engine.call(this, { api ->
                        val account = Engine.engineOf(Engine.inbox(api), network)
                        LoginAgain.after(account.halted(), account.reconnectable()) != LoginAgain.NO
                    }) { result ->
                        if (!isDestroyed) result.fold({ SignalLink.start(applicationContext, it) }, ::showError)
                    }
                },
            )
        }
    }

    private fun showCode(png: ByteArray) {
        val image = picture ?: ImageView(this).apply {
            id = R.id.signal_qr
            adjustViewBounds = true
            contentDescription = getString(R.string.signal_qr_description)
        }.also {
            picture = it
            show(Ui.label(this, getString(R.string.signal_scan)), it)
        }
        fit()
        image.setImageBitmap(BitmapFactory.decodeByteArray(png, 0, png.size))
    }

    /** On its side the phone is lower than the code would be wide, and a camera has to see all of it. */
    private fun fit() {
        picture?.maxHeight = resources.displayMetrics.heightPixels * 6 / 10
    }

    override fun onConfigurationChanged(now: Configuration) {
        super.onConfigurationChanged(now)
        fit()
    }

    private fun showFailure(failed: SignalLinking.Failed) {
        show(
            Ui.label(this, SignalErrors.words(this, failed)).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            },
            button(R.string.thread_try_again) {
                SignalLink.clear()
                showStart()
            },
        )
    }

    private fun button(label: Int, onClick: () -> Unit) = Button(this).apply {
        text = getString(label)
        setOnClickListener { onClick() }
    }

    private fun show(vararg views: View) {
        container.removeAllViews()
        container.addView(Ui.form(this, views.toList()))
    }

    private fun showProgress(text: String?) {
        findViewById<TextView>(R.id.progress).apply {
            this.text = text
            visibility = if (text == null) View.GONE else View.VISIBLE
        }
    }
}
