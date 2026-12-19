package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.format.DateFormat
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

private const val PICK = 71
private const val CHOSEN = "chosen"
private const val MIN_PASSPHRASE = 8

/**
 * Backup settings: the folder, the passphrase, when the last backup finished, and the restore. The passphrase is
 * typed here only to set up or to restore, goes to the engine and is not kept; the key it makes is kept protected.
 */
class BackupActivity : ThemedActivity() {
    private var chosen: String? = null
    private lateinit var settings: BackupSettings

    private lateinit var status: TextView
    private lateinit var folderView: TextView
    private lateinit var pass: EditText
    private lateinit var pass2: EditText
    private lateinit var setupGroup: View
    private lateinit var doneGroup: View
    private lateinit var setup: Button
    private lateinit var restore: Button
    private lateinit var now: Button
    private var busy = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        settings = BackupSettings(this)
        chosen = state?.getString(CHOSEN) ?: intent.getStringExtra(EXTRA_FOLDER)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        fun text(value: String, id: Int = 0) = TextView(this).also {
            it.text = value
            if (id != 0) it.id = id
            it.setPadding(0, dp(8), 0, dp(8))
            column.addView(it)
        }
        status = text("", R.id.backup_status)

        setupGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            fun add(view: View) = group.addView(view)
            add(TextView(this).apply {
                text = "Backups are encrypted with a passphrase. A lost passphrase cannot be recovered, and neither can " +
                    "the backup. Logins are never part of a backup."
            })
            add(Button(this).apply {
                id = R.id.backup_choose
                text = "Choose folder"
                setOnClickListener {
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                        ),
                        PICK,
                    )
                }
            })
            folderView = TextView(this).apply { id = R.id.backup_folder }
            add(folderView)
            pass = password(R.id.backup_pass, "Passphrase")
            pass2 = password(R.id.backup_pass2, "Passphrase again")
            add(pass)
            add(pass2)
            setup = Button(this).apply {
                id = R.id.backup_setup
                text = "Start backing up"
                setOnClickListener { startSetup() }
            }
            add(setup)
            restore = Button(this).apply {
                id = R.id.backup_restore
                text = "Restore from this folder"
                setOnClickListener { startRestore() }
            }
            add(restore)
        }

        doneGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            now = Button(this).apply {
                id = R.id.backup_now
                text = "Back up now"
                setOnClickListener { backUpNow() }
            }
            group.addView(now)
            group.addView(Button(this).apply {
                id = R.id.backup_stop
                text = "Stop backing up"
                setOnClickListener { stop() }
            })
        }

        setContentView(ScrollView(this).apply {
            addView(column)
            setOnApplyWindowInsetsListener { view, insets ->
                val used = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(used.left, used.top, used.right, used.bottom)
                WindowInsets.CONSUMED
            }
        })
        show()
    }

    private fun password(viewId: Int, label: String) = EditText(this).apply {
        id = viewId
        hint = label
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        // The passphrase is never offered to the keyboard's dictionary or the system's autofill.
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString(CHOSEN, chosen)
    }

    override fun onResume() {
        super.onResume()
        show()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data
        if (request != PICK || result != RESULT_OK || uri == null) return
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        chosen = uri.toString()
        show()
    }

    private fun show() {
        val configured = settings.configured
        setupGroup.visibility = if (configured) View.GONE else View.VISIBLE
        doneGroup.visibility = if (configured) View.VISIBLE else View.GONE
        folderView.text = chosen?.let { "Folder: " + (Uri.parse(it).lastPathSegment ?: "chosen") } ?: "No folder chosen"
        status.text = when {
            !configured -> "Backup is off."
            settings.lastFailure.isNotEmpty() && settings.lastOkMS == 0L -> "No backup has finished. Last problem: ${settings.lastFailure}."
            settings.lastOkMS == 0L -> "No backup has finished yet."
            settings.lastFailure.isNotEmpty() ->
                "Last backup finished ${format(settings.lastOkMS)}. The last run failed: ${settings.lastFailure}."
            else -> "Last backup finished ${format(settings.lastOkMS)}."
        }
        val enabled = !busy
        setup.isEnabled = enabled
        restore.isEnabled = enabled
        now.isEnabled = enabled
    }

    private fun format(ms: Long) = DateFormat.format("d MMM yyyy HH:mm", ms).toString()

    private fun busy(on: Boolean, message: String? = null) {
        busy = on
        message?.let { status.text = it }
        if (!on) show() else {
            setup.isEnabled = false
            restore.isEnabled = false
            now.isEnabled = false
        }
    }

    private fun fail(message: String) {
        busy(false)
        status.text = message
    }

    private fun explain(e: Throwable): String = when {
        e.message?.startsWith(BackupWrongPassphrase) == true -> "That passphrase does not open this folder."
        e.message?.startsWith("folder is not a backup folder") == true ->
            "That folder has other files in it. Choose an empty folder or a backup folder."
        e.message?.startsWith("folder has no backup") == true -> "There is no backup in that folder."
        // A restore that stopped halfway: the engine's counts, without its cause.
        e.message?.startsWith("restored ") == true && e.message?.contains(" months (") == true ->
            "${e.message!!.substringBefore("; run it again")}. Run the restore again to finish."
        else -> "It did not work (${e.javaClass.simpleName})."
    }

    private fun startSetup() {
        val uri = chosen ?: return fail("Choose a folder first.")
        val first = pass.text.toString()
        when {
            first.length < MIN_PASSPHRASE -> return fail("Use a passphrase of at least $MIN_PASSPHRASE characters.")
            first != pass2.text.toString() -> return fail("The two passphrases differ.")
        }
        busy(true, "Setting up...")
        val folder = Backup.folderFactory(this, Uri.parse(uri))
        Engine.callFor(this, "messenger", { api -> api.backupSetup(folder, first) }) { result ->
            pass.text.clear()
            pass2.text.clear()
            result.fold({ key ->
                Backup.keyStore(this).save(key)
                key.fill(0)
                settings.configure(uri, Backup.clock())
                Backup.schedule(this)
                busy(false)
                backUpNow()
            }, { fail(explain(it)) })
        }
    }

    private fun backUpNow() {
        busy(true, "Backing up...")
        thread {
            val note = Backup.runNow(this)
            runOnUiThread {
                busy(false)
                if (note != null) status.text = "The backup did not finish: $note."
            }
        }
    }

    private fun stop() {
        AlertDialog.Builder(this)
            .setTitle("Stop backing up?")
            .setMessage("The folder and the backups in it stay. This phone forgets the key, so the passphrase is needed again to continue.")
            .setPositiveButton("Stop") { _, _ ->
                Backup.unschedule(this)
                Backup.keyStore(this).delete()
                settings.clear()
                show()
            }
            .setNegativeButton("Cancel", null)
            .showThemed()
    }

    private fun startRestore() {
        val uri = chosen ?: return fail("Choose a folder first.")
        val passphrase = pass.text.toString()
        if (passphrase.isEmpty()) return fail("Enter the passphrase of the backup.")
        restoreAll(uri, passphrase, confirm = false)
    }

    private fun restoreAll(uri: String, passphrase: String, confirm: Boolean) {
        busy(true, "Restoring...")
        val folder = Backup.folderFactory(this, Uri.parse(uri))
        Engine.call(this, { api ->
            val engines = Backup.engines(api)
            val results = engines.map { (scope, engine) -> JSONObject(engine.backupRestore(folder, passphrase, scope, confirm)) }
            val key = api.backupSetup(folder, passphrase)
            Pair(results, key)
        }) { result ->
            result.fold({ (results, key) ->
                pass.text.clear()
                pass2.text.clear()
                Backup.keyStore(this).save(key)
                key.fill(0)
                settings.configure(uri, Backup.clock())
                Backup.schedule(this)
                val extra = results.first().optJSONObject("extra")
                val map = extra?.keys()?.asSequence()?.associateWith { extra.getString(it) } ?: emptyMap()
                Backup.restoreExtras(this, map)
                busy(false)
                status.text = summary(results)
            }, { e ->
                if (e.message?.startsWith(BackupNeedsConfirm) == true) {
                    busy(false)
                    AlertDialog.Builder(this)
                        .setTitle("Merge the backup into this phone's chats?")
                        .setMessage(
                            "This phone already has chats. The backup only adds what is missing: nothing here is " +
                                "changed or deleted, logins stay as they are, and nothing is sent.",
                        )
                        .setPositiveButton("Merge") { _, _ -> restoreAll(uri, passphrase, confirm = true) }
                        .setNegativeButton("Cancel", null)
                        .showThemed()
                } else {
                    fail(explain(e))
                }
            })
        }
    }

    /** Counts only: never a name or a line of text. */
    private fun summary(results: List<JSONObject>): String {
        val chats = results.sumOf { it.optInt("chats") }
        val messages = results.sumOf { it.optInt("messages") }
        val bad = results.sumOf { it.optJSONArray("missing")?.length() ?: 0 } +
            results.sumOf { it.optJSONArray("damaged")?.length() ?: 0 }
        val base = "Restored $chats chats and $messages messages."
        return if (bad > 0) "$base $bad pieces were missing or damaged; the rest was restored." else base
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_FOLDER = "folder"

        fun intent(context: android.content.Context, folder: String? = null) =
            Intent(context, BackupActivity::class.java).apply { folder?.let { putExtra(EXTRA_FOLDER, it) } }
    }
}
