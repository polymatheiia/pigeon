package dev.polymatheiia.pigeon

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.LinearLayout

private const val MATRIX_SLOT = "slot"

/**
 * Signs a Matrix account in: the server first, then what that server offers. It also says, to somebody without an
 * account, what Matrix is and where to make one. The browser is the phone's own, never a WebView of the app: the
 * password of an OAuth server is typed there and the app does not see it.
 */
class MatrixLoginActivity : MatrixScreen() {
    companion object {
        fun intent(context: Context, slot: String): Intent =
            Intent(context, MatrixLoginActivity::class.java).putExtra(MATRIX_SLOT, slot)

        /**
         * The sign-in that waits for the browser to come back. It lives as long as the process: so does its client.
         * [state] is what its answer has to name; other apps can send an address of the same kind.
         */
        private class Waiting(val slot: String, val gateway: MatrixGateway, val state: String?)

        private var waiting: Waiting? = null

        /** The "state" of an authorisation address, which is in its query or in its fragment. */
        private fun stateOf(address: Uri): String? = runCatching {
            address.getQueryParameter("state") ?: Uri.parse("x:/?" + address.encodedFragment.orEmpty()).getQueryParameter("state")
        }.getOrNull()
    }

    private var slot = ""
    private val session get() = MatrixAccounts.session(this, slot)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        slot = intent.getStringExtra(MATRIX_SLOT) ?: state?.getString(MATRIX_SLOT) ?: waiting?.slot ?: ""
        // An answer can come to a process that did not ask: not even the account is known then.
        if (slot.isEmpty() && intent.data != null && waiting == null) return showLost()
        if (!MatrixAccounts.isSlot(slot)) return finish()
        if (session.softLogin() == null) showServer("") else showAgain()
        // A screen that is made again has had this answer already.
        if (state == null) intent.data?.let(::comeBack)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString(MATRIX_SLOT, slot)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(::comeBack)
    }

    private fun showServer(typed: String): Unit = step { column ->
        kit.text(column, getString(R.string.matrix_login_title), R.style.TextAppearance_App_Title)
        kit.text(column, getString(R.string.matrix_about))
        kit.text(column, getString(R.string.matrix_no_account))
        kit.text(column, getString(R.string.matrix_needs), R.style.TextAppearance_App_Secondary)
        val server = kit.field(column, R.id.matrix_server, getString(R.string.matrix_server_hint), typed)
        server.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        fun ask(then: (MatrixGateway, MatrixServer) -> Unit) {
            val name = server.text.toString().trim()
            if (name.isEmpty()) return say(getString(R.string.matrix_enter_server))
            work({
                val gateway = session.begin(name)
                gateway to session.probe(gateway)
            }) { (gateway, offers) ->
                if (!offers.slidingSync) say(getString(R.string.matrix_no_sliding_sync)) else then(gateway, offers)
            }
        }
        kit.button(column, getString(R.string.matrix_continue), R.id.matrix_continue, kind = Look.Kind.FILLED) {
            ask { gateway, offers -> showSignIn(gateway, offers, name = server.text.toString().trim()) }
        }
        kit.button(column, getString(R.string.matrix_create), R.id.matrix_create) {
            ask { gateway, offers ->
                if (offers.oauth) browse(gateway, create = true) else showElement(offers.url, server.text.toString().trim())
            }
        }
    }

    /** After a soft logout there is nothing to choose: the same server, the same user, the same device. */
    private fun showAgain(): Unit = step { column ->
        val before = session.softLogin() ?: return@step showServer("")
        kit.text(column, getString(R.string.matrix_login_title), R.style.TextAppearance_App_Title)
        kit.text(column, getString(R.string.matrix_sign_in_again, before.userID))
        kit.button(column, getString(R.string.matrix_continue), R.id.matrix_continue, kind = Look.Kind.FILLED) {
            work({
                val gateway = session.begin(before.homeserver)
                gateway to session.probe(gateway)
            }) { (gateway, offers) -> showSignIn(gateway, offers, name = offers.url, user = before.userID) }
        }
    }

    private fun showLost(): Unit = step { column ->
        kit.text(column, getString(R.string.matrix_login_title), R.style.TextAppearance_App_Title)
        kit.text(column, getString(R.string.matrix_sign_in_lost))
        kit.button(column, getString(R.string.action_ok), R.id.matrix_close, kind = Look.Kind.FILLED) { finish() }
    }

    private fun showElement(homeserver: String, typed: String) = step { column ->
        kit.text(column, getString(R.string.matrix_create_in_element))
        kit.button(column, getString(R.string.matrix_create), R.id.matrix_open_element, kind = Look.Kind.FILLED) {
            open("https://app.element.io/#/register?hs_url=" + Uri.encode(homeserver))
            showServer(typed)
        }
    }

    private fun showSignIn(gateway: MatrixGateway, offers: MatrixServer, name: String, user: String = "") = step { column: LinearLayout ->
        kit.text(column, offers.url, R.style.TextAppearance_App_Heading)
        if (!offers.password && !offers.oauth) kit.text(column, getString(R.string.matrix_no_way_in))
        if (offers.oauth) {
            kit.button(column, getString(R.string.matrix_sign_in_browser), R.id.matrix_oauth, kind = Look.Kind.FILLED) {
                browse(gateway, create = false)
            }
        }
        if (offers.password) {
            val who = kit.field(column, R.id.matrix_user, getString(R.string.matrix_user_hint), user)
            val password = kit.field(column, R.id.matrix_password, getString(R.string.matrix_password_hint), "")
            password.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            kit.button(column, getString(R.string.matrix_sign_in), R.id.matrix_sign_in, kind = Look.Kind.FILLED) {
                val typed = who.text.toString().trim()
                val secret = password.text.toString()
                if (typed.isEmpty() || secret.isEmpty()) return@button say(getString(R.string.matrix_enter_both))
                work({
                    session.checkUser(typed)
                    session.signIn(gateway) { gateway.loginPassword(typed, secret) }
                }) { signedIn() }
            }
        }
    }

    private fun browse(gateway: MatrixGateway, create: Boolean): Unit = work({ gateway.oauthStart(create) }) { url ->
        waiting = Waiting(slot, gateway, stateOf(Uri.parse(url)))
        open(url)
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (e: ActivityNotFoundException) {
            say(getString(R.string.matrix_failed, e.message.orEmpty()))
        }
    }

    /**
     * The browser came back. Only a sign-in that is waiting takes it, and only an answer that names its state: any
     * other leaves it waiting. The SDK checks the rest.
     */
    private fun comeBack(address: Uri) {
        if (!address.toString().startsWith(MatrixOAuth.REDIRECT_URI)) return
        val now = waiting ?: return say(getString(R.string.matrix_sign_in_lost))
        if (now.state != null && stateOf(address) != now.state) return
        // The answer that was waited for, taken or refused: it comes once. Without a state only the SDK can tell.
        if (now.state != null) waiting = null
        slot = now.slot
        work({
            session.signIn(now.gateway) { now.gateway.oauthFinish(address.toString()) }
            if (waiting === now) waiting = null
        }) { signedIn() }
    }

    private fun signedIn() {
        startActivity(MatrixVerifyActivity.intent(this, slot))
        setResult(RESULT_OK)
        finish()
    }
}
