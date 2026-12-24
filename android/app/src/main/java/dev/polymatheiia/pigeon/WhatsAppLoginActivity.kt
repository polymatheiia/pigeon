package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

private const val SLOT = "slot"
private const val FLOW = "phone"

/** Whether the account is linked and running, what a login needs to end its stop, and the number it was linked as, or "". */
class WhatsAppLogin(val linked: Boolean, val again: LoginAgain, val number: String)

/**
 * Links a WhatsApp account by the code typed into the official app. Opened only when the owner asks. Nothing
 * here asks for a code by itself, and no call has a timeout of its own: the engine paces and ends them.
 */
class WhatsAppLoginActivity : Screen<WhatsAppLogin>() {
    override val secure get() = true

    companion object {
        fun intent(context: Context, slot: String): Intent =
            Intent(context, WhatsAppLoginActivity::class.java).putExtra(SLOT, slot)
    }

    private val slot get() = intent.getStringExtra(SLOT) ?: error("no account")
    override val network get() = slot
    private lateinit var container: FrameLayout

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.whatsapp_login)
        container = findViewById(R.id.login_container)
        val pending = LoginProgress.pendingStep(slot)
        if (pending != null) {
            showCode(pending)
            // A wait that is running goes on: a second one would be refused, and ending it ends the login.
            if (!LoginProgress.waitingForCode(slot)) waitForCode()
        } else {
            showNumber(null)
        }
    }

    /** A screen that was left for a link that finished closes. An account that WhatsApp unlinked is still in the engine: not that. */
    override fun load(inbox: Inbox, halted: String): WhatsAppLogin {
        val account = Engine.engineOf(inbox, slot)
        val again = LoginAgain.after(halted, account.reconnectable())
        return WhatsAppLogin(account.loggedIn() && again == LoginAgain.NO, again, runCatching { account.accountName() }.getOrDefault(""))
    }

    /** What the last load said, for the number's form. */
    private var again = LoginAgain.NO
    private var linkedNumber = ""

    /** The owner said that the account was checked. */
    private var checked = false

    override fun show(data: WhatsAppLogin) {
        val changed = again != data.again || linkedNumber != data.number
        again = data.again
        linkedNumber = data.number
        if (data.linked) {
            LoginProgress.dropPendingStep(slot)
            finish()
        } else if (changed && showingNumber) {
            showNumber(null)
        } else if (showingCode && LoginProgress.pendingStep(slot) == null && !LoginProgress.waitingForCode(slot)) {
            // The wait ended while this screen was not the one that started it: its code is spent.
            showNumber(null)
        }
    }

    /** Whether the code is on screen. */
    private var showingCode = false

    /** Whether the number is asked for, and no code was asked for with it. */
    private var showingNumber = false

    private fun showNumber(message: String?) {
        showError(null)
        showingCode = false
        showingNumber = true
        if (again == LoginAgain.CHECK && !checked) {
            show(
                Ui.label(this, getString(R.string.login_check_first)),
                Button(this).apply {
                    text = getString(R.string.login_checked)
                    setOnClickListener { checked = true; showNumber(null) }
                },
            )
            return
        }
        val number = EditText(this).apply {
            id = R.id.wa_number
            hint = "+48123456789"
            inputType = InputType.TYPE_CLASS_PHONE
            setSingleLine()
            // Only the number the chats are of can be linked again.
            setText(linkedNumber)
        }
        lateinit var get: Button
        get = Button(this).apply {
            id = R.id.wa_get_code
            text = getString(R.string.thread_get_code)
            setOnClickListener {
                val typed = number.text.toString().trim()
                if (typed.isEmpty()) {
                    showError(IllegalArgumentException(getString(R.string.thread_enter_the_number_with_its)))
                    return@setOnClickListener
                }
                // Until the call returns: a second tap would ask for a second code.
                isEnabled = false
                askForCode(typed)
            }
        }
        // The warning is about new accounts.
        val warning = if (again == LoginAgain.NO) listOf(Ui.label(this, getString(R.string.thread_link_one_new_account_at))) else emptyList()
        show(*warning.toTypedArray(), Ui.label(this, getString(R.string.thread_the_phone_number_of_the)), number, get)
        message?.let { showError(Exception(it)) }
    }

    /** Starts the link and asks for the code: this is the one request that reaches WhatsApp. */
    private fun askForCode(number: String) {
        showError(null)
        showingNumber = false
        showProgress(getString(R.string.thread_working))
        val afterStop = again != LoginAgain.NO
        Engine.call(this, { api ->
            val account = Engine.engineOf(Engine.inbox(api), slot)
            val first = parseStep(if (afterStop) account.logInAgain(CHECKED_ACCOUNT, FLOW) else account.startLogin(FLOW))
            check(first.type == "user_input") { getString(R.string.thread_unsupported_login_step, first.type) }
            parseStep(account.submitInput(JSONObject().put("phone_number", number).toString()))
        }) { result ->
            // Kept even if the screen is gone by now.
            result.onSuccess { step -> if (step.type == "display_and_wait") LoginProgress.keepPendingStep(slot, step) }
            if (isDestroyed) return@call
            showProgress(null)
            result.fold({ step ->
                if (step.type == "display_and_wait") {
                    showCode(step)
                    waitForCode()
                } else {
                    showFailure(getString(R.string.thread_unsupported_login_step, step.type))
                }
            }, { showFailure(it.message ?: it.toString()) })
        }
    }

    private fun showCode(step: Step) {
        showError(null)
        showingCode = true
        showingNumber = false
        show(
            Ui.label(this, getString(R.string.thread_on_the_phone_whatsapp_settings)),
            Ui.code(this, R.id.wa_code, grouped(step.displayData)),
            Ui.label(this, getString(R.string.thread_the_code_works_for_a)),
        )
    }

    /** One wait for the code to be entered. Leaving the screen leaves it running. */
    private fun waitForCode() {
        Engine.waitWhatsApp(this, slot) { result ->
            if (isDestroyed) return@waitWhatsApp
            result.fold({ step ->
                if (step.type == "complete") {
                    finish()
                } else {
                    showFailure(getString(R.string.thread_unsupported_login_step, step.type))
                }
            }, { showFailure(it.message ?: it.toString()) })
        }
    }

    /** The engine's message, and a way back to the number that asks for nothing. */
    private fun showFailure(message: String) {
        showingCode = false
        showingNumber = false
        show(
            Ui.label(this, message),
            Button(this).apply {
                id = R.id.wa_try_again
                text = getString(R.string.thread_try_again)
                setOnClickListener { showNumber(null) }
            },
        )
    }

    private fun show(vararg views: android.view.View) {
        container.removeAllViews()
        container.addView(Ui.form(this, views.toList()))
    }

    private fun showProgress(text: String?) {
        findViewById<TextView>(R.id.progress).apply {
            this.text = text
            visibility = if (text == null) android.view.View.GONE else android.view.View.VISIBLE
        }
    }

    /** A code of 8 characters is shown as ABCD-1234. */
    private fun grouped(code: String) =
        if (code.length == 8 && '-' !in code) "${code.take(4)}-${code.drop(4)}" else code
}
