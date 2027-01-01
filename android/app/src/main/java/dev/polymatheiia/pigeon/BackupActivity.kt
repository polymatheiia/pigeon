package dev.polymatheiia.pigeon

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
    private lateinit var held: TextView
    private lateinit var folderView: TextView
    private lateinit var pass: EditText
    private lateinit var pass2: EditText
    private lateinit var setupGroup: View
    private lateinit var doneGroup: View
    private lateinit var owedGroup: LinearLayout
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
        text(getString(R.string.backup_open), appearance = R.style.TextAppearance_App_Title).isAccessibilityHeading = true
        status = text("", R.id.backup_status)
        // Above both forms: it holds before the backup is set up and after.
        if (Simplex.available) text(getString(R.string.backup_simplex_warning), R.id.backup_simplex_warning, R.style.TextAppearance_App_Secondary)

        setupGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            fun add(view: View) = group.addView(view)
            add(TextView(this).apply {
                setTextAppearance(R.style.TextAppearance_App_Secondary)
                setPadding(0, gap, 0, gap)
                text = getString(R.string.backup_backups_are_encrypted_with_a)
            })
            add(look.button(Look.Kind.TONAL).apply {
                id = R.id.backup_choose
                text = getString(R.string.backup_choose_folder)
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
            pass = password(R.id.backup_pass, getString(R.string.backup_passphrase))
            pass2 = password(R.id.backup_pass2, getString(R.string.backup_passphrase_again))
            add(fieldLabel(getString(R.string.backup_passphrase), R.id.backup_pass))
            add(pass)
            add(fieldLabel(getString(R.string.backup_passphrase_again), R.id.backup_pass2))
            add(pass2)
            setup = look.button().apply {
                id = R.id.backup_setup
                text = getString(R.string.backup_start_backing_up)
                setOnClickListener { startSetup() }
            }
            add(setup)
            restore = look.button(Look.Kind.TONAL).apply {
                id = R.id.backup_restore
                text = getString(R.string.backup_restore_from_this_folder)
                setOnClickListener { startRestore() }
            }
            add(restore)
            (restore.layoutParams as LinearLayout.LayoutParams).topMargin = gap
        }

        doneGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { group ->
            column.addView(group)
            now = look.button().apply {
                id = R.id.backup_now
                text = getString(R.string.backup_back_up_now)
                setOnClickListener { backUpNow() }
            }
            group.addView(now)
            owedGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            group.addView(owedGroup)
            val kit = SettingsKit(this)
            kit.switch(group, R.id.backup_disappearing, getString(R.string.backup_keep_disappearing), settings.keepDisappearing) {
                settings.keepDisappearing = it
                show()
            }
            held = TextView(this, null, 0, R.style.App_Banner_Danger).apply { id = R.id.backup_timed_warning }
            group.addView(held)
            kit.text(group, getString(R.string.backup_keep_disappearing_note), R.style.TextAppearance_App_Secondary)
            group.addView(look.button(Look.Kind.TEXT).apply {
                id = R.id.backup_stop
                text = getString(R.string.backup_stop_backing_up)
                setOnClickListener { stop() }
            })
        }

        setContentView(ScrollView(this).apply {
            addView(column)
            fitSystemBars(this)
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
        folderView.text = chosen?.let { getString(R.string.backup_folder) + (Uri.parse(it).lastPathSegment ?: "chosen") } ?: getString(R.string.backup_no_folder_chosen)
        status.text = BackupWork.note ?: when {
            !configured -> getString(R.string.backup_backup_is_off)
            settings.lastFailure.isNotEmpty() && settings.lastOkMS == 0L -> getString(R.string.backup_no_backup_has_finished_last, settings.lastFailure)
            settings.lastOkMS == 0L -> getString(R.string.backup_no_backup_has_finished_yet)
            settings.lastFailure.isNotEmpty() ->
                getString(R.string.backup_last_backup_finished_the_last, format(settings.lastOkMS), settings.lastFailure)
            else -> getString(R.string.backup_last_backup_finished, format(settings.lastOkMS))
        }
        val why = settings.timedHeld
        held.visibility = if (why.isEmpty() || settings.keepDisappearing) View.GONE else View.VISIBLE
        held.text = getString(R.string.backup_simplex_holds_timed, why)
        val enabled = !BackupWork.busy
        setup.isEnabled = enabled
        restore.isEnabled = enabled
        now.isEnabled = enabled
        showOwed()
    }

    /** Asks about each account whose earlier chats the last restore could not take, once it is logged in. */
    private fun showOwed() {
        val owed = if (settings.configured) settings.owed else emptySet()
        if (owed.isEmpty()) return owedGroup.removeAllViews()
        val app = applicationContext
        Engine.read(app, { api -> networkItems(app, Engine.inbox(api)).filter { it.network in owed && it.opened && it.loggedIn } }) { result ->
            if (isDestroyed) return@read
            owedGroup.removeAllViews()
            result.getOrDefault(emptyList()).forEach { item ->
                owedGroup.addView(TextView(this).apply {
                    setTextAppearance(R.style.TextAppearance_App_Body)
                    text = getString(R.string.backup_owed, item.label)
                })
                owedGroup.addView(look.button(Look.Kind.TONAL).apply {
                    text = getString(R.string.backup_owed_restore, item.label)
                    isEnabled = !BackupWork.busy
                    setOnClickListener { askOwed(item, restore = true) }
                })
                owedGroup.addView(look.button(Look.Kind.TEXT).apply {
                    text = getString(R.string.backup_owed_skip, item.label)
                    isEnabled = !BackupWork.busy
                    setOnClickListener { askOwed(item, restore = false) }
                })
            }
        }
    }

    private fun askOwed(item: NetworkItem, restore: Boolean) {
        confirming?.dismiss()
        confirming = AlertDialog.Builder(this)
            .setTitle(getString(if (restore) R.string.backup_owed_restore else R.string.backup_owed_skip, item.label))
            .setMessage(getString(if (restore) R.string.backup_owed_restore_ask else R.string.backup_owed_skip_ask, item.label))
            .setPositiveButton(getString(if (restore) R.string.backup_owed_yes else R.string.backup_owed_no)) { _, _ ->
                if (restore) {
                    restoreOwed(item)
                } else {
                    settings.paid(item.network)
                    show()
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .showThemed()
    }

    private fun restoreOwed(item: NetworkItem) {
        val app = applicationContext
        val network = item.network
        BackupWork.begin(getString(R.string.backup_restoring))
        Engine.call(app, { api -> Backup.restoreOwed(app, network, Backup.engines(api).first { it.first == network }.second) }) { result ->
            result.fold({ restored ->
                if (restored != null) Engine.announce(network)
                val nothing = restored != null && restored.optInt("chats") == 0 && restored.optInt("messages") == 0
                BackupWork.end(
                    when {
                        restored == null -> null
                        nothing -> getString(R.string.backup_owed_nothing, item.label)
                        else -> summary(listOf(restored))
                    },
                )
            }, { BackupWork.end(getString(R.string.backup_owed_failed, item.label, explain(it))) })
        }
    }

    private fun format(ms: Long) = Times.dayClock(ms, java.util.TimeZone.getDefault(), java.util.Locale.getDefault(), Times.hour24(this), year = true)

    private fun fail(message: String) = BackupWork.end(message)

    private fun explain(e: Throwable): String = when {
        e.message == Backup.ALREADY_RUNNING -> getString(R.string.backup_owed_busy)
        e.message?.startsWith(BackupWrongPassphrase) == true -> "That passphrase does not open this folder."
        e.message?.startsWith(BackupWeakPassphrase) == true -> getString(R.string.backup_that_passphrase_is_easy_to_guess)
        e.message?.startsWith("folder is not a backup folder") == true ->
            getString(R.string.backup_that_folder_has_other_files)
        e.message?.startsWith("folder has no backup") == true -> "There is no backup in that folder."
        // A restore that stopped halfway: the engine's counts, without its cause.
        e.message?.startsWith("restored ") == true && e.message?.contains(" months (") == true ->
            "${e.message!!.substringBefore("; run it again")}. Run the restore again to finish."
        else -> getString(R.string.backup_it_did_not_work, e.javaClass.simpleName)
    }

    private fun startSetup() {
        val uri = chosen ?: return fail(getString(R.string.backup_choose_a_folder_first))
        val first = pass.text.toString()
        when {
            first.isEmpty() -> return fail(getString(R.string.backup_enter_the_passphrase_of_the))
            first != pass2.text.toString() -> return fail(getString(R.string.backup_the_two_passphrases_differ))
        }
        // From here the engine's answer needs no screen: it keeps the key and the settings by itself.
        val app = applicationContext
        BackupWork.begin(getString(R.string.backup_setting_up))
        val folder = Backup.folderFactory(app, Uri.parse(uri))
        Engine.callFor(app, Accounts.HOME, { api -> api.backupSetup(folder, first) }) { result ->
            BackupWork.screen?.clearPassphrases()
            result.fold({ key ->
                Backup.keyStore(app).save(key)
                key.fill(0)
                BackupSettings(app).configure(uri, Backup.clock())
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
        BackupWork.begin(getString(R.string.backup_backing_up))
        thread {
            val note = try { Backup.runNow(app) } catch (t: Throwable) { t.javaClass.simpleName }
            // Only now: the system may start the daily run at once, and of two runs one is refused as a failure.
            // If the app dies before this, the chat list schedules it.
            Backup.schedule(app)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                BackupWork.end(note?.let { getString(R.string.backup_the_backup_did_not_finish, it) })
            }
        }
    }

    private fun stop() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.backup_stop_backing_up2))
            .setMessage(getString(R.string.backup_the_folder_and_the_backups))
            .setPositiveButton(getString(R.string.backup_stop)) { _, _ ->
                Backup.unschedule(this)
                Backup.keyStore(this).delete()
                settings.clear()
                BackupWork.forgetNote()
                show()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .showThemed()
    }

    private fun startRestore() {
        val uri = chosen ?: return fail(getString(R.string.backup_choose_a_folder_first))
        val passphrase = pass.text.toString()
        if (passphrase.isEmpty()) return fail(getString(R.string.backup_enter_the_passphrase_of_the))
        restoreAll(uri, passphrase, confirm = false)
    }

    private fun restoreAll(uri: String, passphrase: String, confirm: Boolean) {
        val app = applicationContext
        BackupWork.begin(getString(R.string.backup_restoring))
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
                        BackupWork.end(getString(R.string.backup_this_phone_already_has_chats))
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
            .setTitle(getString(R.string.backup_merge_the_backup_into_this))
            .setMessage(
                getString(R.string.backup_this_phone_already_has_chats2),
            )
            .setPositiveButton(getString(R.string.backup_merge)) { _, _ -> restoreAll(uri, passphrase, confirm = true) }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .showThemed()
    }

    /** Counts only: never a name or a line of text. */
    private fun summary(results: List<JSONObject>): String {
        val chats = results.sumOf { it.optInt("chats") }
        val messages = results.sumOf { it.optInt("messages") }
        val bad = results.sumOf { it.optJSONArray("missing")?.length() ?: 0 } +
            results.sumOf { it.optJSONArray("damaged")?.length() ?: 0 }
        val base = getString(R.string.backup_restored_chats_and_messages, chats, messages)
        return if (bad > 0) getString(R.string.backup_pieces_were_missing_or_damaged, base, bad) else base
    }

    companion object {
        const val EXTRA_FOLDER = "folder"

        fun intent(context: android.content.Context, folder: String? = null) =
            Intent(context, BackupActivity::class.java).apply { folder?.let { putExtra(EXTRA_FOLDER, it) } }
    }
}
