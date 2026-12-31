package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

private const val SLOT = "slot"
private const val PICK = 1
private const val SOURCE_URL = "https://github.com/simplex-chat/simplex-chat/tree/v7.1.10"
private const val CONDITIONS_URL = "https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/PRIVACY.md"

/**
 * One SimpleX account: making its profile or moving one in from a file or by link, connecting by link, the owner's own link, the Tor switch and removing it.
 * What it shows follows the [SimplexSession].
 */
class SimplexLoginActivity : ThemedActivity() {
    override val secure get() = true

    private val slot by lazy { intent.getStringExtra(SLOT) ?: NetworkKind.SIMPLEX.id }
    private var source: SimplexSource? = null
    private var listener: ((SxState) -> Unit)? = null
    private lateinit var column: LinearLayout
    private val kit by lazy { SettingsKit(this) }
    private var shownPhase: SxPhase? = null
    private var dialog: AlertDialog? = null
    /** The profile being moved in, until it is in the account. */
    private var moving: Moving? = null
    private var mayMove: () -> Unit = {}
    private lateinit var moveBox: LinearLayout

    /** A move in hand. It outlives a screen made anew, and answers whichever screen there is. */
    private class Moving(val move: SimplexMove) {
        var screen: SimplexLoginActivity? = null
        var working = true
        var fault: SxMoveFault? = null
        var installed = false
        /** Set while a link is downloaded: how much of it is here. */
        var link = false
        var percent = 0
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = resources.getDimensionPixelSize(R.dimen.space_m)
            setPadding(side, side, side, side)
        }
        setContentView(ScrollView(this).apply { addView(column) })
        fitSystemBars(findViewById(android.R.id.content))
        moving = (lastNonConfigurationInstance as Moving?)?.also { it.screen = this }
        render(null)
        Engine.read(this, { api -> Engine.inbox(api).sources.filterIsInstance<SimplexSource>().firstOrNull { it.network == slot } }) { result ->
            if (isDestroyed) return@read
            val found = result.getOrNull()
            source = found
            if (found == null) return@read render(null)
            val l: (SxState) -> Unit = { state -> runOnUiThread { if (!isDestroyed) render(state) } }
            listener = l
            found.session.listen(l)
            render(found.session.state)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRetainNonConfigurationInstance(): Any? = moving

    override fun onDestroy() {
        dialog?.dismiss()
        moving?.screen = null
        // Left for good: what is not in the account yet is dropped.
        if (isFinishing) dropMove()
        listener?.let { source?.session?.unlisten(it) }
        super.onDestroy()
    }

    private fun render(state: SxState?) {
        // The same phase keeps what is on the screen: only the refusal under it changes.
        if (state != null && state.phase == shownPhase) return showError(state.error)
        shownPhase = state?.phase
        column.removeAllViews()
        kit.text(column, Accounts.name(slot), R.style.TextAppearance_App_Title).isAccessibilityHeading = true
        kit.text(column, getString(R.string.sx_notice), R.style.TextAppearance_App_Secondary)
        val session = source?.session
        when {
            state == null || session == null ->
                kit.text(column, getString(if (Simplex.available) R.string.sx_starting else R.string.sx_not_built)).id = R.id.sx_status
            state.phase == SxPhase.STARTING -> kit.text(column, getString(R.string.sx_starting)).id = R.id.sx_status
            state.phase == SxPhase.NEEDS_PROFILE -> newProfile(session, state)
            state.phase == SxPhase.MOVED -> moved(session)
            state.phase == SxPhase.RESTORED -> restored(session)
            state.phase == SxPhase.READY -> ready(session, state)
            else -> stopped(session, state)
        }
        val bottom = column.childCount
        if (session != null) {
            kit.button(column, getString(R.string.sx_remove), R.id.sx_remove) { confirmRemove() }
        }
        kit.text(column, getString(R.string.sx_licences), R.style.TextAppearance_App_Caption)
        kit.button(column, getString(R.string.sx_source), R.id.sx_source) { browse(SOURCE_URL) }
        errorView(bottom)
        showError(state?.error.orEmpty())
        if (state?.phase == SxPhase.NEEDS_PROFILE) showMove()
    }

    private fun errorView(at: Int) {
        column.addView(
            TextView(this, null, 0, R.style.App_Banner_Danger).apply {
                id = R.id.sx_error
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                visibility = View.GONE
            },
            // Above what is at the bottom of every state.
            at,
        )
    }

    private fun showError(text: CharSequence) {
        val view = column.findViewById<TextView>(R.id.sx_error) ?: return
        view.text = text
        view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun newProfile(session: SimplexSession, state: SxState) {
        kit.button(column, getString(R.string.sx_conditions_read), R.id.sx_conditions_read) { browse(CONDITIONS_URL) }
        val accept = look.paint(CheckBox(this), Look.Kind.CONTROL).apply {
            id = R.id.sx_accept
            text = getString(R.string.sx_conditions_accept)
            minHeight = kit.px(R.dimen.touch_min)
        }
        column.addView(accept)
        val name = kit.field(column, R.id.sx_name, getString(R.string.sx_name_label), state.name)
        column.addView(Ui.fieldLabel(this, getString(R.string.sx_name_label), name), column.indexOfChild(name))
        name.isEnabled = state.name.isEmpty()
        torSwitch(session)
        lateinit var create: Button
        create = kit.button(column, getString(R.string.sx_create), R.id.sx_create, kind = Look.Kind.FILLED) {
            create.isEnabled = false
            session.createProfile(name.text.toString())
            // A refusal leaves the screen as it is, so the button comes back once it was answered.
            Engine.call(this, { session.idle() }) { create.isEnabled = accept.isChecked && moving == null }
        }
        kit.heading(column, getString(R.string.sx_move_heading))
        kit.text(column, getString(R.string.sx_move_note), R.style.TextAppearance_App_Secondary)
        val pick = kit.button(column, getString(R.string.sx_move), R.id.sx_move) {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK,
            )
        }
        val link = kit.field(column, R.id.sx_move_link, getString(R.string.sx_move_link_hint), "")
        link.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        kit.text(column, getString(R.string.sx_move_link_note), R.style.TextAppearance_App_Secondary)
        val fetch = kit.button(column, getString(R.string.sx_move_download), R.id.sx_move_download) {
            download(session, link.text.toString())
        }
        val mayRestore = restoreSection()
        moveBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(moveBox)
        fun mayCreate() {
            create.isEnabled = moving == null && accept.isChecked && name.text.isNotBlank()
            pick.isEnabled = moving == null && accept.isChecked
            fetch.isEnabled = pick.isEnabled && link.text.isNotBlank()
            mayRestore?.invoke(pick.isEnabled)
            // A download goes on the way it began: the switch is not to say Tor while it goes without.
            column.findViewById<View>(R.id.sx_tor)?.isEnabled = moving == null
        }
        mayMove = ::mayCreate
        accept.setOnCheckedChangeListener { _, _ -> mayCreate() }
        name.addTextChangedListener(changed(::mayCreate))
        link.addTextChangedListener(changed(::mayCreate))
        mayCreate()
    }

    /**
     * Bringing a profile back from the backup, with the passphrase typed again: it gives away the identity. Returns
     * what enables it, or null when this phone has no backup folder.
     */
    private fun restoreSection(): ((Boolean) -> Unit)? {
        kit.heading(column, getString(R.string.sx_restore_heading))
        val folder = BackupSettings(this).folder
        if (folder == null) {
            kit.text(column, getString(R.string.sx_restore_needs_folder), R.style.TextAppearance_App_Secondary)
            return null
        }
        kit.text(column, getString(R.string.sx_restore_note), R.style.TextAppearance_App_Secondary)
        val pass = kit.field(column, R.id.sx_restore_pass, getString(R.string.backup_passphrase), "")
        pass.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        pass.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var find: Button
        find = kit.button(column, getString(R.string.sx_restore_find), R.id.sx_restore_find) {
            find.isEnabled = false
            showError("")
            found.removeAllViews()
            val app = applicationContext
            val passphrase = pass.text.toString()
            Engine.call(app, { backups(app, Uri.parse(folder), passphrase) }) { result ->
                if (isDestroyed) return@call
                find.isEnabled = true
                result.fold({ (list, damaged) ->
                    if (damaged) kit.text(found, getString(R.string.sx_restore_damaged)).id = R.id.sx_restore_damaged
                    if (list.isEmpty() && !damaged) kit.text(found, getString(R.string.sx_restore_none)).id = R.id.sx_restore_empty
                    for ((scope, title, at) in list) {
                        val words = getString(
                            R.string.sx_restore_this, title,
                            Times.dayClock(at, java.util.TimeZone.getDefault(), java.util.Locale.getDefault(), Times.hour24(this), year = true),
                        )
                        kit.button(found, words, R.id.sx_restore_go, kind = Look.Kind.FILLED) {
                            pass.text.clear()
                            found.removeAllViews()
                            restore(Uri.parse(folder), passphrase, scope)
                        }
                    }
                }, {
                    val wrong = it.message?.startsWith(BackupWrongPassphrase) == true
                    showError(getString(if (wrong) R.string.sx_restore_wrong else R.string.sx_restore_failed))
                })
            }
        }
        column.addView(found)
        return { may: Boolean -> find.isEnabled = may && pass.text.isNotEmpty() }.also {
            pass.addTextChangedListener(changed { mayMove() })
        }
    }

    /**
     * The profiles the folder holds: the scope, the name and when. The second value says that a backup was passed
     * over because it is damaged. Blocks.
     */
    private fun backups(app: Context, folder: Uri, passphrase: String): Pair<List<Triple<String, String, Long>>, Boolean> {
        val handle = Backup.folderFactory(app, folder)
        val staging = java.io.File(app.cacheDir, "sx-backups")
        return try {
            var damaged = false
            Accounts.slots(NetworkKind.SIMPLEX).mapNotNull { scope ->
                val said = try {
                    Mobile.blobsInfo(handle, passphrase, scope, staging.path)
                } catch (e: Exception) {
                    // Only this one is passed over: a wrong passphrase or an unreadable folder fails them all.
                    if (e.message?.startsWith(Mobile.BackupDamaged) != true) throw e
                    damaged = true
                    ""
                }
                if (said.isEmpty()) return@mapNotNull null
                val info = JSONObject(said)
                Triple(scope, info.optString("title"), info.optLong("doneMS"))
            } to damaged
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun restore(folder: Uri, passphrase: String, scope: String) {
        val app = applicationContext
        val taken = begin() ?: return
        moveStep(taken) {
            taken.move.restore(Backup.folderFactory(app, folder), passphrase, scope)
            Engine.moveInSimplex(app, taken.move)
            taken.installed = true
        }
    }

    /** A profile that was brought back and can be read. It is not started until the owner says the old phone is gone. */
    private fun restored(session: SimplexSession) {
        moving = null
        val arrived = session.restored ?: return
        kit.text(column, getString(R.string.sx_restore_arrived, arrived.name, arrived.chats)).id = R.id.sx_status
        if (arrived.others.isNotEmpty()) kit.text(column, getString(R.string.sx_move_others, arrived.others.joinToString(", ")))
        if (arrived.missing > 0) kit.text(column, getString(R.string.sx_move_missing, arrived.missing))
        kit.text(column, getString(R.string.sx_restore_read), R.style.TextAppearance_App_Secondary)
        // Before anything connects: the old phone's way to the servers, as far as the backup says.
        kit.text(
            column,
            getString(
                when (arrived.tor) {
                    "on" -> R.string.sx_restore_tor_on
                    "off" -> R.string.sx_restore_tor_off
                    else -> R.string.sx_restore_tor_unknown
                },
            ),
        )
        torSwitch(session)
        column.addView(TextView(this, null, 0, R.style.App_Banner_Danger).apply { text = getString(R.string.sx_restore_warning) })
        val lost = look.paint(CheckBox(this), Look.Kind.CONTROL).apply {
            id = R.id.sx_restore_lost
            text = getString(R.string.sx_restore_lost)
            minHeight = kit.px(R.dimen.touch_min)
        }
        column.addView(lost)
        lateinit var start: Button
        start = kit.button(column, getString(R.string.sx_move_start), R.id.sx_move_start, kind = Look.Kind.FILLED) {
            start.isEnabled = false
            session.confirmRestore(column.findViewById<Switch>(R.id.sx_tor).isChecked)
        }
        start.isEnabled = false
        lost.setOnCheckedChangeListener { _, on -> start.isEnabled = on }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data
        if (request == PICK && result == RESULT_OK && uri != null) picked(uri)
    }

    private fun begin(): Moving? {
        if (moving != null) return null
        showError("")
        return Moving(SimplexMove(applicationContext, slot)).also {
            it.screen = this
            moving = it
        }
    }

    /** The owner pasted the link of the old app's "Migrate to another device". */
    private fun download(session: SimplexSession, link: String) {
        val taken = begin() ?: return
        taken.link = true
        val tor = session.tor
        moveStep(taken) {
            taken.move.download(link, tor) { done, total ->
                val percent = if (total > 0) (done * 100 / total).toInt() else 0
                if (percent == taken.percent) return@download
                taken.percent = percent
                taken.screen?.let { it.runOnUiThread { it.showPercent() } }
            }
            taken.link = false
        }
    }

    private fun showPercent() {
        val taken = moving ?: return
        column.findViewById<TextView>(R.id.sx_move_status)?.text = getString(R.string.sx_move_downloading, taken.percent)
    }

    /** The owner chose the file. Its content is only ever in the app's own folder, and only until it is unpacked. */
    internal fun picked(uri: Uri) {
        val application = applicationContext
        val taken = begin() ?: return
        moveStep(taken) {
            val resolver = application.contentResolver
            val size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
            checkNotNull(resolver.openInputStream(uri)).use { taken.move.read(it, size) }
        }
    }

    /** One step of the move, off the main thread. Its end is shown by the screen there is then. */
    private fun moveStep(taken: Moving, work: () -> Unit) {
        taken.working = true
        taken.fault = null
        showMove()
        Engine.call(applicationContext, { work() }) { result ->
            taken.working = false
            result.onFailure { taken.fault = (it as? SxMoveError)?.fault ?: SxMoveFault.FAILED }
            taken.screen?.showMove()
        }
    }

    /** Draws where the move stands. A refusal is said in words. */
    private fun showMove() {
        val taken = moving ?: return
        // The account has a new core: the screen is made anew for it.
        if (taken.installed) {
            moving = null
            recreate()
            return
        }
        if (!::moveBox.isInitialized) return
        moveBox.removeAllViews()
        mayMove()
        if (taken.working) {
            if (!taken.link) {
                kit.text(moveBox, getString(R.string.sx_move_working))
                return
            }
            kit.text(moveBox, "").id = R.id.sx_move_status
            showPercent()
            kit.button(moveBox, getString(R.string.sx_move_cancel), R.id.sx_move_cancel) { dropMove() }
            return
        }
        val fault = taken.fault ?: return askPassphrase(taken)
        if (fault == SxMoveFault.WRONG_PASSPHRASE) askPassphrase(taken) else dropMove()
        // Beside what was just touched: the screen is long.
        val refusal = TextView(this, null, 0, R.style.App_Banner_Danger).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            text = getString(
                when (fault) {
                    SxMoveFault.WRONG_PASSPHRASE -> R.string.sx_move_wrong_passphrase
                    SxMoveFault.DAMAGED -> R.string.sx_move_damaged
                    SxMoveFault.NO_SPACE -> R.string.sx_move_no_space
                    SxMoveFault.NEWER -> R.string.sx_move_newer
                    SxMoveFault.LINK -> R.string.sx_move_bad_link
                    SxMoveFault.DOWNLOAD -> R.string.sx_move_download_failed
                    SxMoveFault.FAILED -> R.string.sx_move_failed
                    SxMoveFault.BACKUP_PASSPHRASE -> R.string.sx_restore_wrong
                    SxMoveFault.HERE -> R.string.sx_restore_here
                },
            )
        }
        moveBox.addView(refusal, 0)
    }

    private fun askPassphrase(taken: Moving) {
        val field = kit.field(moveBox, R.id.sx_passphrase, getString(R.string.sx_move_passphrase), "")
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        kit.button(moveBox, getString(R.string.sx_move_unlock), R.id.sx_unlock, kind = Look.Kind.FILLED) {
            showError("")
            val passphrase = field.text.toString()
            field.text.clear()
            val application = applicationContext
            // Into the account at once, and not started: nothing that happens to this screen or this process loses it.
            moveStep(taken) {
                taken.move.unlock(passphrase)
                Engine.moveInSimplex(application, taken.move)
                taken.installed = true
            }
        }
        kit.button(moveBox, getString(R.string.sx_move_cancel), R.id.sx_move_cancel) { dropMove() }
    }

    private fun dropMove() {
        val dropped = moving ?: return
        moving = null
        dropped.move.stop()
        // It waits for a step that is running, so not here.
        Engine.calls.execute { dropped.move.discard() }
        if (!isDestroyed && ::moveBox.isInitialized) {
            moveBox.removeAllViews()
            mayMove()
        }
    }

    /** A profile that was brought here and waits for the owner's word about the old app. */
    private fun moved(session: SimplexSession) {
        moving = null
        val arrived = session.moved ?: return
        kit.text(column, getString(R.string.sx_move_arrived, arrived.name, arrived.chats)).id = R.id.sx_status
        if (arrived.others.isNotEmpty()) kit.text(column, getString(R.string.sx_move_others, arrived.others.joinToString(", ")))
        if (arrived.missing > 0) kit.text(column, getString(R.string.sx_move_missing, arrived.missing))
        kit.text(column, getString(R.string.sx_move_plain), R.style.TextAppearance_App_Secondary)
        column.addView(TextView(this, null, 0, R.style.App_Banner_Danger).apply { text = getString(R.string.sx_move_stop_old) })
        val stopped = look.paint(CheckBox(this), Look.Kind.CONTROL).apply {
            id = R.id.sx_move_stopped
            text = getString(R.string.sx_move_stopped)
            minHeight = kit.px(R.dimen.touch_min)
        }
        column.addView(stopped)
        lateinit var start: Button
        start = kit.button(column, getString(R.string.sx_move_start), R.id.sx_move_start, kind = Look.Kind.FILLED) {
            start.isEnabled = false
            session.confirmMove()
        }
        start.isEnabled = false
        stopped.setOnCheckedChangeListener { _, on -> start.isEnabled = on }
        kit.button(column, getString(R.string.sx_move_cancel), R.id.sx_move_cancel) {
            confirmRemove(R.string.sx_move_undo_ask)
        }
    }

    private fun ready(session: SimplexSession, state: SxState) {
        kit.text(column, getString(R.string.sx_connected_as, state.name)).id = R.id.sx_status
        kit.heading(column, getString(R.string.sx_connect_heading))
        val link = kit.field(column, R.id.sx_link, getString(R.string.sx_link_hint), "")
        link.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        lateinit var connect: Button
        connect = kit.button(column, getString(R.string.sx_connect), R.id.sx_connect, kind = Look.Kind.FILLED) {
            connect.isEnabled = false
            showError("")
            Engine.call(this, { session.plan(link.text.toString()) }) { result ->
                if (isDestroyed) return@call
                connect.isEnabled = true
                result.fold({ answered(session, it, link) }, { showError(it.message.orEmpty()) })
            }
        }
        val linkNote = kit.note(column, R.id.sx_connect_note)
        linkNote.visibility = View.GONE

        kit.heading(column, getString(R.string.sx_address_heading))
        val shown = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun ask(make: () -> String) {
            showError("")
            Engine.call(this, { make() }) { result ->
                if (isDestroyed) return@call
                result.fold({ showLink(shown, it) }, { showError(it.message.orEmpty()) })
            }
        }
        kit.button(column, getString(R.string.sx_address_show), R.id.sx_address) { ask { session.address(true) } }
        kit.button(column, getString(R.string.sx_address_once), R.id.sx_invite) { ask { session.invitation() } }
        column.addView(shown)
        torSwitch(session)
    }

    private fun answered(session: SimplexSession, plan: SxPlan, field: EditText) {
        val refusal = when {
            plan.kind == "error" -> R.string.sx_link_bad
            plan.status == "ownLink" -> R.string.sx_link_own
            plan.status == "known" -> R.string.sx_link_known
            plan.status.startsWith("connecting") -> R.string.sx_link_connecting
            else -> 0
        }
        if (refusal != 0) return note(getString(refusal))
        dialog = AlertDialog.Builder(this)
            .setMessage(
                if (plan.kind == "groupLink") getString(R.string.sx_join_ask, plan.name.ifEmpty { getString(R.string.sx_a_group) })
                else getString(R.string.sx_connect_ask, plan.name.ifEmpty { getString(R.string.sx_this_person) }),
            )
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.sx_connect)) { _, _ ->
                Engine.call(this, { session.connect(plan) }) { result ->
                    if (isDestroyed) return@call
                    result.fold({
                        field.text.clear()
                        note(getString(R.string.sx_request_sent))
                    }, { showError(it.message.orEmpty()) })
                }
            }
            .showThemed()
    }

    private fun note(text: String) = column.findViewById<TextView>(R.id.sx_connect_note).run {
        this.text = text
        visibility = View.VISIBLE
    }

    private fun showLink(into: LinearLayout, link: String) {
        into.removeAllViews()
        kit.text(into, link).apply {
            id = R.id.sx_own_link
            setTextIsSelectable(true)
        }
        qr(link)?.let { picture ->
            into.addView(
                ImageView(this).apply {
                    id = R.id.sx_qr
                    setImageBitmap(picture)
                    adjustViewBounds = true
                    contentDescription = getString(R.string.sx_qr)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
        kit.button(into, getString(R.string.sx_copy)) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SimpleX", link))
        }
        kit.button(into, getString(R.string.sx_share)) {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null))
        }
    }

    /** Black on white whatever the look: a camera has to read it. */
    private fun qr(text: String): Bitmap? = runCatching {
        val size = 600
        val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 4))
        val pixels = IntArray(size * size) { if (bits.get(it % size, it / size)) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
    }.getOrNull()

    private fun torSwitch(session: SimplexSession) {
        column.addView(
            look.paint(Switch(this), Look.Kind.CONTROL).apply {
                id = R.id.sx_tor
                text = getString(R.string.sx_tor)
                minHeight = kit.px(R.dimen.touch_min)
                isChecked = session.tor
                setOnCheckedChangeListener { _, on ->
                    Engine.call(this@SimplexLoginActivity, { session.setTor(on) }) { result ->
                        if (!isDestroyed) result.onFailure { showError(it.message.orEmpty()) }
                    }
                }
            },
        )
    }

    private fun stopped(session: SimplexSession, state: SxState) {
        kit.text(column, Halts.banner(state.stopped, Accounts.name(slot)).toString()).id = R.id.sx_status
        kit.button(column, getString(R.string.start_again), R.id.sx_again, kind = Look.Kind.FILLED) { session.startAgain() }
    }

    private fun confirmRemove(question: Int = R.string.sx_remove_ask) {
        dialog = AlertDialog.Builder(this)
            .setMessage(getString(question))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.sx_remove)) { _, _ ->
                Engine.call(this, { Engine.removeSimplex(applicationContext, slot) }) { result ->
                    if (isDestroyed) return@call
                    result.fold({ finish() }, { showError(it.message.orEmpty()) })
                }
            }
            .showThemed()
    }

    private fun browse(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    private fun changed(then: () -> Unit) = object : TextWatcher {
        override fun afterTextChanged(text: Editable) = then()
        override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
    }

    companion object {
        fun intent(context: Context, slot: String): Intent = Intent(context, SimplexLoginActivity::class.java).putExtra(SLOT, slot)
    }
}
