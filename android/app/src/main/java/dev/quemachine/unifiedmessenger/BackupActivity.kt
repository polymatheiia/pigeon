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
 * What a backup action is doing, kept apart from the screen: a screen that is turned, or left, does not lose the
 * action or forget that it is under way, and its end never needs a screen. Only the main thread touches it.
 */
internal object BackupWork {
    var busy = false
        private set

    /** The line the last action left: "Restoring...", a failure, a summary. Shown by whichever screen is up, until the next action. */
    var note: String? = null
        private set

    /** The screen that is up, if any. */
    var screen: BackupActivity? = null

    fun begin(message: String) {
        busy = true
        note = message
        screen?.show()
    }

    fun end(message: String? = null) {
        busy = false
        note = message
        screen?.show()
    }

    fun forgetNote() {
        note = null
    }

    fun reset() {
        busy = false
        note = null
        screen = null
    }
}

/**
 * Backup settings: the folder, the passphrase, when the last backup finished, and the restore. The passphrase is
 * typed here only to set up or to restore, goes to the engine and is not kept by the app's own state; the key it makes
 * is kept protected. Kept in memory as a Kotlin String is, though: a String cannot be zeroed, so the passphrase lives in
 * the process (the dialog listener and the engine callback) until the garbage collector takes it. The risk is a read of
 * the process's memory; the field is cleared and the screen is FLAG_SECURE, but that is all a String allows.
 */
class BackupActivity : ThemedActivity() {
    override val secure get() = true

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
    private var confirming: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        settings = BackupSettings(this)
        chosen = state?.getString(CHOSEN) ?: intent.getStringExtra(EXTRA_FOLDER)
        BackupWork.screen = this
        val side = resources.getDimensionPixelSize(R.dimen.space_l)
        val gap = resources.getDimensionPixelSize(R.dimen.space_s)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(side, side, side, side)
        }
        fun text(value: String, id: Int = 0, appearance: Int = R.style.TextAppearance_App_Body) = TextView(this).also {
            it.text = value
            if (id != 0) it.id = id
            it.setTextAppearance(appearance)
            it.setPadding(0, gap, 0, gap)
            column.addView(it)
        }
        text("Backup", appearance = R.style.TextAppearance_App_Title).isAccessibilityHeading = true
        status = text("", R.id.backup_status)

        setupGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            fun add(view: View) = group.addView(view)
            add(TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_App_Secondary)
                setPadding(0, gap, 0, gap)
                text = "Backups are encrypted with a passphrase. A lost passphrase cannot be recovered, and neither can " +
                    "the backup. Logins are never part of a backup."
            })
            add(look.button().apply {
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
            folderView = TextView(this).apply { id = R.id.backup_folder; setTextAppearance(R.style.TextAppearance_App_Body); setPadding(0, gap, 0, gap) }
            add(folderView)
            pass = password(R.id.backup_pass, "Passphrase")
            pass2 = password(R.id.backup_pass2, "Passphrase again")
            add(fieldLabel("Passphrase", R.id.backup_pass))
            add(pass)
            add(fieldLabel("Passphrase again", R.id.backup_pass2))
            add(pass2)
            setup = look.button().apply {
                id = R.id.backup_setup
                text = "Start backing up"
                setOnClickListener { startSetup() }
            }
            add(setup)
            restore = look.button().apply {
                id = R.id.backup_restore
                text = "Restore from this folder"
                setOnClickListener { startRestore() }
            }
            add(restore)
        }

        doneGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            now = look.button().apply {
                id = R.id.backup_now
                text = "Back up now"
                setOnClickListener { backUpNow() }
            }
            group.addView(now)
            group.addView(look.button(Look.Kind.TEXT).apply {
                id = R.id.backup_stop
                text = "Stop backing up"
                setOnClickListener { stop() }
            })
        }

        setContentView(ScrollView(this).apply {
            addView(column)
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val used = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    view.setPadding(used.left, used.top, used.right, used.bottom)
                    WindowInsets.CONSUMED
                }
            }
        })
        show()
    }

    /** The name of a field, which stays when its hint is gone. */
    private fun fieldLabel(text: String, field: Int) = TextView(this).apply {
        this.text = text
        labelFor = field
        setTextAppearance(R.style.TextAppearance_App_Caption)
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

    override fun onDestroy() {
        confirming?.dismiss()
        confirming = null
        if (BackupWork.screen === this) BackupWork.screen = null
        // Leaving for good ends the screen's say; a turn of the screen does not.
        if (isFinishing && !BackupWork.busy) BackupWork.forgetNote()
        super.onDestroy()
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
        BackupWork.forgetNote()
        show()
    }

    internal fun show() {
        val configured = settings.configured
        setupGroup.visibility = if (configured) View.GONE else View.VISIBLE
        doneGroup.visibility = if (configured) View.VISIBLE else View.GONE
        folderView.text = chosen?.let { "Folder: " + (Uri.parse(it).lastPathSegment ?: "chosen") } ?: "No folder chosen"
        status.text = BackupWork.note ?: when {
            !configured -> "Backup is off."
            settings.lastFailure.isNotEmpty() && settings.lastOkMS == 0L -> "No backup has finished. Last problem: ${settings.lastFailure}."
            settings.lastOkMS == 0L -> "No backup has finished yet."
            settings.lastFailure.isNotEmpty() ->
                "Last backup finished ${format(settings.lastOkMS)}. The last run failed: ${settings.lastFailure}."
            else -> "Last backup finished ${format(settings.lastOkMS)}."
        }
        val enabled = !BackupWork.busy
        setup.isEnabled = enabled
        restore.isEnabled = enabled
        now.isEnabled = enabled
    }

    private fun format(ms: Long) = Times.dayClock(ms, java.util.TimeZone.getDefault(), java.util.Locale.getDefault(), Times.hour24(this), year = true)

    private fun fail(message: String) = BackupWork.end(message)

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
        // From here the engine's answer needs no screen: it keeps the key and the settings by itself.
        val app = applicationContext
        BackupWork.begin("Setting up...")
        val folder = Backup.folderFactory(app, Uri.parse(uri))
        Engine.callFor(app, "messenger", { api -> api.backupSetup(folder, first) }) { result ->
            BackupWork.screen?.clearPassphrases()
            result.fold({ key ->
                Backup.keyStore(app).save(key)
                key.fill(0)
                BackupSettings(app).configure(uri, Backup.clock())
                Backup.schedule(app)
                BackupWork.end()
                backUpNow(app)
            }, { BackupWork.end(explain(it)) })
        }
    }

    private fun clearPassphrases() {
        pass.text.clear()
        pass2.text.clear()
    }

    private fun backUpNow() = backUpNow(applicationContext)

    private fun backUpNow(app: android.content.Context) {
        BackupWork.begin("Backing up...")
        thread {
            val note = try { Backup.runNow(app) } catch (t: Throwable) { t.javaClass.simpleName }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                BackupWork.end(note?.let { "The backup did not finish: $it." })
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
                BackupWork.forgetNote()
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
        val app = applicationContext
        BackupWork.begin("Restoring...")
        val folder = Backup.folderFactory(app, Uri.parse(uri))
        Engine.call(app, { api ->
            val engines = Backup.engines(api)
            val results = engines.map { (scope, engine) -> JSONObject(engine.backupRestore(folder, passphrase, scope, confirm)) }
            val key = api.backupSetup(folder, passphrase)
            Backup.oweScopesWithoutEngine(app, engines.map { it.first })
            Pair(results, key)
        }) { result ->
            // What the restore did is kept whether or not a screen is there to see it.
            result.fold({ (results, key) ->
                BackupWork.screen?.clearPassphrases()
                Backup.keyStore(app).save(key)
                key.fill(0)
                BackupSettings(app).configure(uri, Backup.clock())
                Backup.schedule(app)
                val extra = results.first().optJSONObject("extra")
                val map = extra?.keys()?.asSequence()?.associateWith { extra.getString(it) } ?: emptyMap()
                Backup.restoreExtras(app, map)
                BackupWork.end(summary(results))
            }, { e ->
                if (e.message?.startsWith(BackupNeedsConfirm) == true) {
                    val screen = BackupWork.screen
                    if (screen == null) {
                        // Nobody is looking and the passphrase is not kept: the next screen says what to do.
                        BackupWork.end("This phone already has chats. Open Backup and restore again to merge the backup in.")
                    } else {
                        BackupWork.end()
                        screen.askToMerge(uri, passphrase)
                    }
                } else {
                    BackupWork.end(explain(e))
                }
            })
        }
    }

    private fun askToMerge(uri: String, passphrase: String) {
        confirming?.dismiss()
        confirming = AlertDialog.Builder(this)
            .setTitle("Merge the backup into this phone's chats?")
            .setMessage(
                "This phone already has chats. The backup only adds what is missing: nothing here is " +
                    "changed or deleted, logins stay as they are, and nothing is sent.",
            )
            .setPositiveButton("Merge") { _, _ -> restoreAll(uri, passphrase, confirm = true) }
            .setNegativeButton("Cancel", null)
            .showThemed()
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

    companion object {
        const val EXTRA_FOLDER = "folder"

        fun intent(context: android.content.Context, folder: String? = null) =
            Intent(context, BackupActivity::class.java).apply { folder?.let { putExtra(EXTRA_FOLDER, it) } }
    }
}
