package dev.polymatheiia.pigeon

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The browser's way back from a Matrix server's sign-in page, and the only thing of Matrix that other apps can start.
 * It shows nothing and hands on nothing but the address it was given, to the sign-in screen.
 */
class MatrixRedirectActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val address = intent.data
        if (address != null && address.toString().startsWith(MatrixOAuth.REDIRECT_URI)) {
            startActivity(
                Intent(this, MatrixLoginActivity::class.java).setData(address)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }
}
