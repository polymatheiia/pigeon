package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType

private const val VERIFY_SLOT = "slot"

/**
 * Makes a login trusted: by emoji with another device of the owner, or by the recovery key; and turns the key backup
 * on. A new recovery key is shown once and kept nowhere.
 */
class MatrixVerifyActivity : MatrixScreen() {
    companion object {
        fun intent(context: Context, slot: String): Intent =
            Intent(context, MatrixVerifyActivity::class.java).putExtra(VERIFY_SLOT, slot)
    }

    private val session get() = MatrixAccounts.session(this, intent.getStringExtra(VERIFY_SLOT).orEmpty())
    private var listening: MatrixSession? = null

    /** Whether this screen asked, and so is the side that starts the emoji. */
    private var asked = false

    /**
     * True from the moment a new recovery key is asked for until the owner says they have it. It is shown once and
     * kept nowhere, so until then neither Back nor news of a verification takes the screen.
     */
    private var holding = false
        set(value) {
            if (field == value) return
            field = value
            if (value) stay.take() else stay.release()
        }
    private val stay = BackTaken(this) {}

    /** What Android calls before 16, see [BackTaken]. */
    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("GestureBackNavigation") // from 16 on, stay does it
    override fun onBackPressed() {
        if (!holding) finish()
    }

    private val listener = object : MatrixListener {
        override fun verification(step: MatrixVerification) = runOnUiThread { show(step) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (!MatrixAccounts.isSlot(intent.getStringExtra(VERIFY_SLOT).orEmpty())) return finish()
        listening = session.also { it.listen(listener) }
        refresh()
    }

    override fun onDestroy() {
        listening?.unlisten(listener)
        super.onDestroy()
    }

    private fun gateway(): MatrixGateway {
        session.resume()
        return checkNotNull(session.gateway) { getString(R.string.matrix_not_signed_in) }
    }

    private fun refresh(): Unit = work({ gateway().trust() to session.userID }) { (trust, user) -> showTrust(trust, user.orEmpty()) }

    private fun showTrust(trust: MatrixTrust, user: String): Unit = step { column ->
        kit.text(column, getString(R.string.matrix_verify_title), R.style.TextAppearance_App_Title)
        kit.text(column, getString(R.string.matrix_signed_in_as, user), R.style.TextAppearance_App_Secondary)
        kit.text(column, getString(if (trust.verified) R.string.matrix_verified else R.string.matrix_unverified))
        if (!trust.verified && trust.otherDevices) {
            kit.button(column, getString(R.string.matrix_verify_other), R.id.matrix_verify_other, kind = Look.Kind.FILLED) {
                asked = true
                work({ gateway().requestVerification() }) { say(getString(R.string.matrix_verify_waiting)) }
            }
        }
        kit.text(
            column,
            getString(
                when (trust.recovery) {
                    MatrixTrust.Recovery.ON -> R.string.matrix_backup_on
                    MatrixTrust.Recovery.INCOMPLETE -> R.string.matrix_backup_incomplete
                    MatrixTrust.Recovery.OFF -> R.string.matrix_backup_off
                    MatrixTrust.Recovery.UNKNOWN -> R.string.matrix_backup_unknown
                },
            ),
        )
        if (trust.recovery == MatrixTrust.Recovery.INCOMPLETE || (!trust.verified && trust.recovery == MatrixTrust.Recovery.ON)) {
            val key = kit.field(column, R.id.matrix_recovery, getString(R.string.matrix_recovery_hint), "")
            key.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            kit.button(column, getString(R.string.matrix_use_recovery), R.id.matrix_use_recovery) {
                val typed = key.text.toString().trim()
                if (typed.isNotEmpty()) work({ gateway().recover(typed) }) { refresh() }
            }
        }
        if (trust.recovery == MatrixTrust.Recovery.OFF) {
            kit.button(column, getString(R.string.matrix_turn_on_backup), R.id.matrix_backup) {
                holding = true
                // Nothing to tap meanwhile: leaving would lose the key, and asking twice would replace it.
                step {}
                work(
                    { gateway().enableRecovery() },
                    failed = {
                        holding = false
                        showTrust(trust, user)
                    },
                    done = ::showKey,
                )
            }
        }
        kit.button(column, getString(R.string.matrix_done), R.id.matrix_done) { finish() }
    }

    private fun showKey(key: String) = step { column ->
        kit.text(column, getString(R.string.matrix_new_key))
        kit.text(column, key, R.style.TextAppearance_App_Heading).apply {
            id = R.id.matrix_new_key
            setTextIsSelectable(true)
        }
        kit.button(column, getString(R.string.matrix_done), R.id.matrix_done) {
            holding = false
            refresh()
        }
    }

    private fun show(verification: MatrixVerification) {
        if (isFinishing || isDestroyed || holding) return
        when (verification) {
            is MatrixVerification.Requested -> step { column ->
                asked = false
                say("")
                kit.text(column, getString(R.string.matrix_verify_requested, verification.device))
                kit.button(column, getString(R.string.matrix_accept), R.id.matrix_accept, kind = Look.Kind.FILLED) {
                    work({ gateway().acceptVerification() }) {}
                }
                kit.button(column, getString(android.R.string.cancel)) { cancel() }
            }
            is MatrixVerification.Accepted -> if (asked) work({ gateway().startEmoji() }) {}
            is MatrixVerification.Emojis -> step { column ->
                say("")
                kit.text(column, getString(R.string.matrix_compare))
                val list = verification.emojis.joinToString("\n") { (emoji, name) -> "$emoji  $name" }
                kit.text(column, list, R.style.TextAppearance_App_Heading).id = R.id.matrix_emojis
                kit.button(column, getString(R.string.matrix_match), R.id.matrix_match, kind = Look.Kind.FILLED) {
                    work({ gateway().confirmEmoji() }) { say(getString(R.string.matrix_working)) }
                }
                kit.button(column, getString(R.string.matrix_no_match), R.id.matrix_no_match) { cancel() }
            }
            MatrixVerification.Done -> refresh()
            MatrixVerification.Cancelled -> {
                refresh()
                say(getString(R.string.matrix_verify_cancelled))
            }
        }
    }

    private fun cancel(): Unit = work({ gateway().cancelVerification() }) { refresh() }
}
