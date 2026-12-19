package dev.quemachine.unifiedmessenger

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

/**
 * Links a WhatsApp account by the code typed into the official app. Opened only when the owner asks. Nothing
 * here asks for a code by itself, and no call has a timeout of its own: the engine paces and ends them.
 */
class WhatsAppLoginActivity : Screen<Boolean>() {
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
        val pending = Engine.pendingWhatsApp[slot]
        if (pending != null) {
            showCode(pending)
            // A wait that is running goes on: a second one would be refused, and ending it ends the login.
            if (slot !in Engine.waitingWhatsApp) waitForCode()
        } else {
            showNumber(null)
        }
    }

    /** Whether the account is linked, so that a screen that was left for a link that finished closes. */
    override fun load(api: EngineApi, halted: String): Boolean = account(api).loggedIn()

    /** The account's own engine; the one the screen is given is Messenger's. */
    private fun account(api: EngineApi): EngineNetwork = (Engine.inbox(api).source(slot) as EngineSource).api

    override fun show(data: Boolean) {
        if (data) {
            Engine.pendingWhatsApp.remove(slot)
            finish()
        } else if (showingCode && Engine.pendingWhatsApp[slot] == null && slot !in Engine.waitingWhatsApp) {
            // The wait ended while this screen was not the one that started it: its code is spent.
            showNumber(null)
        }
    }

    /** Whether the code is on screen. */
    private var showingCode = false

    private fun showNumber(message: String?) {
        showError(null)
        showingCode = false
        val number = EditText(this).apply {
            id = R.id.wa_number
            hint = "+48123456789"
            inputType = InputType.TYPE_CLASS_PHONE
            setSingleLine()
        }
        lateinit var get: Button
        get = Button(this).apply {
            id = R.id.wa_get_code
            text = "Get code"
            setOnClickListener {
                val typed = number.text.toString().trim()
                if (typed.isEmpty()) {
                    showError(IllegalArgumentException("Enter the number with its country code, like +48123456789"))
                    return@setOnClickListener
                }
                // Until the call returns: a second tap would ask for a second code.
                isEnabled = false
                askForCode(typed)
            }
        }
        show(
            TextView(this).apply { text = "Link one new account at a time and leave two quiet weeks between them." },
            TextView(this).apply { text = "The phone number of the WhatsApp account, with its country code:" },
            number,
            get,
        )
        message?.let { showError(Exception(it)) }
    }

    /** Starts the link and asks for the code: this is the one request that reaches WhatsApp. */
    private fun askForCode(number: String) {
        showError(null)
        showProgress("Working…")
        Engine.call(this, { api ->
            val account = account(api)
            val first = parseStep(account.startLogin(FLOW))
            check(first.type == "user_input") { "unsupported login step ${first.type}" }
            parseStep(account.submitInput(JSONObject().put("phone_number", number).toString()))
        }) { result ->
            // Kept even if the screen is gone by now.
            result.onSuccess { step -> if (step.type == "display_and_wait") Engine.pendingWhatsApp[slot] = step }
            if (isDestroyed) return@call
            showProgress(null)
            result.fold({ step ->
                if (step.type == "display_and_wait") {
                    showCode(step)
                    waitForCode()
                } else {
                    showFailure("unsupported login step ${step.type}")
                }
            }, { showFailure(it.message ?: it.toString()) })
        }
    }

    private fun showCode(step: Step) {
        showError(null)
        showingCode = true
        show(
            TextView(this).apply { text = "On the phone: WhatsApp > Settings > Linked devices > Link a device > Link with phone number instead, then type this code." },
            TextView(this).apply {
                id = R.id.wa_code
                text = grouped(step.displayData)
                textSize = 40f
            },
            TextView(this).apply { text = "The code works for a few minutes. This screen closes when the account is linked." },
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
                    showFailure("unsupported login step ${step.type}")
                }
            }, { showFailure(it.message ?: it.toString()) })
        }
    }

    /** The engine's message, and a way back to the number that asks for nothing. */
    private fun showFailure(message: String) {
        showingCode = false
        show(
            TextView(this).apply { text = message },
            Button(this).apply {
                id = R.id.wa_try_again
                text = "Try again"
                setOnClickListener { showNumber(null) }
            },
        )
    }

    private fun show(vararg views: android.view.View) {
        container.removeAllViews()
        container.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(32, 32, 32, 32)
                views.forEach(::addView)
            },
        )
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
