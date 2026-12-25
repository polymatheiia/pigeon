package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.view.View

/** How long a log out waits for the key backup before it says that it is not there yet. */
private const val UPLOAD_LIMIT_MS = 30_000L

/**
 * Asks before a Matrix account is logged out, after it looked at what that would take with it: whether this is the
 * last verified device and whether every key is in the backup. One dialog from the start to the answer, and the
 * owner can go on at any moment.
 */
internal fun askMatrixLogOut(screen: ThemedActivity, item: NetworkItem, logOut: () -> Unit) {
    val application = screen.applicationContext
    fun words(id: Int) = screen.getString(id, item.label)
    val dialog = AlertDialog.Builder(screen)
        .setMessage(words(R.string.matrix_log_out_checking))
        .setNegativeButton(screen.getString(R.string.action_cancel), null)
        .setNeutralButton(screen.getString(R.string.matrix_log_out_wait), null)
        .setPositiveButton(screen.getString(R.string.matrix_log_out_anyway)) { _, _ -> logOut() }
        .showThemed()
    val wait = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

    fun check() {
        wait.visibility = View.GONE
        dialog.setMessage(words(R.string.matrix_log_out_checking))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(R.string.matrix_log_out_anyway)
        Engine.call(screen, { MatrixAccounts.session(application, item.network).logoutRisk(UPLOAD_LIMIT_MS) }) { result ->
            if (screen.isDestroyed || !dialog.isShowing) return@call
            val risk = result.getOrDefault(MatrixLogoutRisk())
            val loss = risk.loss?.let { "\n\n" + screen.getString(it) }.orEmpty()
            dialog.setMessage(words(R.string.matrix_log_out_ask) + loss)
            if (!risk.lossy) dialog.getButton(AlertDialog.BUTTON_POSITIVE).setText(R.string.thread_log_out)
            if (risk.waitable) wait.visibility = View.VISIBLE
        }
    }
    // Set after showing, so that it does not close the dialog.
    wait.setOnClickListener { check() }
    check()
}
