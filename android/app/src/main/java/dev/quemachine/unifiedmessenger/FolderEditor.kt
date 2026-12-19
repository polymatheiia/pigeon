package dev.quemachine.unifiedmessenger

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat

/** What a folder's name must be, said before the engine is asked: it refuses the same names. */
object FolderNames {
    fun problem(name: String, others: List<Folder>, editing: Long): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Give the folder a name."
            trimmed.equals("all", ignoreCase = true) -> "\"All\" is the first tab already. Pick another name."
            others.any { it.id != editing && it.name.trim().equals(trimmed, ignoreCase = true) } -> "Another folder has that name."
            else -> null
        }
    }
}

/** Which folders a row is in, from each folder's rows. A person is in a folder if any of their chats is. */
object FolderMembership {
    fun contains(folderRows: List<PersonRow>, row: PersonRow): Boolean {
        val keys = row.members.map { it.key }.toSet()
        return folderRows.any { listed -> listed.members.any { it.key in keys } }
    }
}

/** The names the icons have for a person who cannot see them. */
private fun iconLabel(name: String) = name.replaceFirstChar { it.uppercase() }

/**
 * The folders: the first tab (All, always there), then each folder with buttons to move it up or down, edit it
 * and delete it. Moving is by buttons, so it needs no drag. Built in code from the tokens.
 */
/** The folders, and the networks a rule can name: the ones this install has. */
class EditorData(val folders: List<Folder>, val networks: List<Pair<String, String>>)

class FolderEditorActivity : Screen<EditorData>() {
    private lateinit var column: LinearLayout
    private lateinit var list: LinearLayout
    private var folders = emptyList<Folder>()
    private lateinit var listLook: ListLook

    private fun px(dimen: Int) = resources.getDimensionPixelSize(dimen)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        listLook = ListLook.of(this)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = px(R.dimen.space_l)
            setPadding(pad, pad, pad, pad)
        }
        layoutInflater.inflate(R.layout.banner, column, true)
        text(column, getString(R.string.folders_open), R.style.TextAppearance_App_Title).isAccessibilityHeading = true
        text(column, getString(R.string.folders_a_folder_is_a_tab), R.style.TextAppearance_App_Secondary)
        button(column, getString(R.string.folders_new_folder), R.id.folder_new, filled = true) { form(null) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(list)
        content(
            ScrollView(this).apply {
                setBackgroundColor(listLook.palette.surface)
                addView(column)
            },
        )
    }

    override fun load(inbox: Inbox, halted: String): EditorData =
        EditorData(inbox.folders(), inbox.sources.map { it.network to it.label })

    private var networks = emptyList<Pair<String, String>>()

    override fun show(loaded: EditorData) {
        networks = loaded.networks
        val data = loaded.folders
        folders = data
        listLook = ListLook.of(this)
        list.removeAllViews()
        card(list).apply {
            addView(TextView(context).apply {
                text = getString(R.string.folders_all)
                setTextAppearance(R.style.TextAppearance_App_Body)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(listLook.palette.onSurface)
            })
            addView(TextView(context).apply {
                text = getString(R.string.folders_first_tab_always_there)
                setTextAppearance(R.style.TextAppearance_App_Caption)
                setTextColor(listLook.palette.muted)
            })
        }
        if (data.isEmpty()) {
            text(list, getString(R.string.folders_no_folders_yet), R.style.TextAppearance_App_Secondary).setPadding(0, px(R.dimen.space_m), 0, 0)
        }
        data.forEachIndexed { index, folder ->
            card(list).apply {
                addView(TextView(context).apply {
                    text = folder.name
                    setTextAppearance(R.style.TextAppearance_App_Body)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(listLook.palette.onSurface)
                    val picture = FolderIcons.drawable(folder.icon)
                    if (picture != 0) {
                        val icon = context.getDrawable(picture)!!.mutate()
                        val size = Math.round(textSize * 1.2f)
                        icon.setBounds(0, 0, size, size)
                        icon.setTint(listLook.palette.onSurface)
                        setCompoundDrawablesRelative(icon, null, null, null)
                        compoundDrawablePadding = px(R.dimen.space_s)
                    }
                })
                addView(TextView(context).apply {
                    text = if (folder.people == 0) getString(R.string.folders_nobody_in_it) else resources.getQuantityString(R.plurals.people_count, folder.people, folder.people)
                    setTextAppearance(R.style.TextAppearance_App_Caption)
                    setTextColor(listLook.palette.muted)
                })
                addView(FlowRow(context).apply {
                    setPadding(0, px(R.dimen.space_xs), 0, 0)
                    if (index > 0) addView(small(getString(R.string.folders_move_up), getString(R.string.folders_move_up2, folder.name), true) { move(folder, true) })
                    if (index < data.size - 1) addView(small(getString(R.string.folders_move_down), getString(R.string.folders_move_down2, folder.name), true) { move(folder, false) })
                    addView(small(getString(R.string.folders_edit), getString(R.string.folders_edit2, folder.name), true) { form(folder) })
                    addView(small(getString(R.string.delete_request), getString(R.string.folders_delete, folder.name), true) { confirmDelete(folder) })
                })
            }
        }
    }

    private fun text(parent: ViewGroup, value: String, appearance: Int) = TextView(this).also {
        it.text = value
        it.setTextAppearance(appearance)
        it.setTextColor(if (appearance == R.style.TextAppearance_App_Secondary) listLook.palette.muted else listLook.palette.onSurface)
        it.setPadding(0, px(R.dimen.space_xs), 0, px(R.dimen.space_xs))
        parent.addView(it)
    }

    private fun card(parent: ViewGroup) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val pad = px(R.dimen.space_m)
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_m)
            setColor(listLook.palette.surfaceContainerLow)
        }
        parent.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(R.dimen.space_s)
        })
    }

    private fun button(parent: ViewGroup, label: String, id: Int, filled: Boolean, onClick: () -> Unit) =
        Button(this).also {
            it.id = id
            it.text = label
            style(it, filled, true)
            it.setOnClickListener { onClick() }
            parent.addView(it)
        }

    /** An outlined button (or a filled one), 48 dp at least, a disabled one drawn flat and dimmed in words as well. */
    private fun style(button: Button, filled: Boolean, enabled: Boolean) {
        button.isAllCaps = false
        button.minHeight = px(R.dimen.touch_min)
        button.minimumHeight = px(R.dimen.touch_min)
        button.minWidth = px(R.dimen.touch_min)
        button.minimumWidth = px(R.dimen.touch_min)
        button.setPadding(px(R.dimen.space_m), 0, px(R.dimen.space_m), 0)
        button.setTextAppearance(R.style.TextAppearance_App_Body)
        button.isEnabled = enabled
        val p = listLook.palette
        button.background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_l)
            setColor(if (filled && enabled) p.accent else p.surface)
            setStroke(Math.max(1, resources.displayMetrics.density.toInt()), if (enabled) (if (filled) p.accent else p.outline) else p.surfaceContainerHigh)
        }
        button.setTextColor(if (!enabled) p.muted else if (filled) p.onAccent else p.onSurface)
        // This screen paints its own buttons: the look leaves them be.
        look.paint(button, Look.Kind.KEEP)
    }

    private fun small(label: String, description: String, enabled: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label
        contentDescription = description
        style(this, false, enabled)
        setOnClickListener { onClick() }
        layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun move(folder: Folder, up: Boolean) {
        showError(null)
        Engine.call(this, { api -> api.moveFolder(folder.id, up) }) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }

    private fun confirmDelete(folder: Folder) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.folders_delete_folder))
            .setMessage(getString(R.string.folders_delete_the_folder_the_chats, folder.name))
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.delete_request)) { _, _ ->
                showError(null)
                Engine.call(this, { api -> api.deleteFolder(folder.id) }) { result ->
                    result.onFailure(::showError)
                    refresh()
                }
            }.showThemed()
    }

    /** The name and icon of a new folder, or of [editing]. The dialog stays open until the name is accepted. */
    private fun form(editing: Folder?) {
        var icon = editing?.icon.orEmpty()
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = px(R.dimen.space_l)
            setPadding(pad, pad, pad, 0)
        }
        view.addView(TextView(this).apply {
            text = getString(R.string.folders_name)
            labelFor = R.id.folder_name
            setTextAppearance(R.style.TextAppearance_App_Caption)
            setTextColor(listLook.palette.muted)
        })
        val name = EditText(this).apply {
            id = R.id.folder_name
            hint = getString(R.string.folders_folder_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
            setText(editing?.name.orEmpty())
            setSelection(text.length)
        }
        view.addView(name)
        val problem = TextView(this).apply {
            id = R.id.folder_form_error
            setTextAppearance(R.style.TextAppearance_App_Body)
            setTextColor(listLook.palette.danger)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        view.addView(problem)
        view.addView(TextView(this).apply {
            text = getString(R.string.folders_icon)
            setTextAppearance(R.style.TextAppearance_App_Caption)
            setTextColor(listLook.palette.muted)
            setPadding(0, px(R.dimen.space_m), 0, px(R.dimen.space_xs))
        })
        val choices = FlowRow(this)
        val picks = mutableListOf<Pair<String, View>>()
        fun mark() = picks.forEach { (key, v) -> paintChoice(v, key == icon) }
        for (key in listOf("") + FolderIcons.names) {
            val choice: View = if (key.isEmpty()) {
                Button(this).apply {
                    text = getString(R.string.folders_no_icon)
                    setOnClickListener { icon = ""; mark() }
                }
            } else {
                ImageButton(this).apply {
                    setImageResource(FolderIcons.drawable(key))
                    contentDescription = iconLabel(key)
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    setOnClickListener { icon = key; mark() }
                }
            }
            choice.minimumHeight = px(R.dimen.touch_min)
            choice.minimumWidth = px(R.dimen.touch_min)
            (choice as? Button)?.apply { isAllCaps = false; setTextAppearance(R.style.TextAppearance_App_Body); setPadding(px(R.dimen.space_m), 0, px(R.dimen.space_m), 0) }
            choice.layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(R.dimen.touch_min)).apply { marginEnd = px(R.dimen.space_xs) }
            picks += key to choice
            choices.addView(choice)
        }
        mark()
        view.addView(choices)

        // Rules: who goes into the folder without being added by hand. Every rule that is ticked has to hold.
        val rules = editing?.rules ?: FolderRules()
        view.addView(TextView(this).apply {
            text = getString(R.string.folders_put_people_in_automatically)
            setTextAppearance(R.style.TextAppearance_App_Body)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(listLook.palette.onSurface)
            isAccessibilityHeading = true
            setPadding(0, px(R.dimen.space_l), 0, 0)
        })
        view.addView(TextView(this).apply {
            text = getString(R.string.folders_nothing_ticked_only_the_chats)
            setTextAppearance(R.style.TextAppearance_App_Caption)
            setTextColor(listLook.palette.muted)
        })
        fun tick(label: String, checked: Boolean, id: Int = View.NO_ID) = CheckBox(this).apply {
            this.id = id
            text = label
            isChecked = checked
            setTextAppearance(R.style.TextAppearance_App_Body)
            minHeight = px(R.dimen.touch_min)
            view.addView(this)
        }
        val groups = tick(getString(R.string.folders_only_groups), rules.groupsOnly, R.id.folder_rule_groups)
        val unread = tick(getString(R.string.folders_only_people_with_something_unread), rules.unreadOnly, R.id.folder_rule_unread)
        val requests = tick(getString(R.string.folders_message_requests), rules.requests, R.id.folder_rule_requests)
        val muted = tick(getString(R.string.folders_leave_out_muted_chats), rules.excludeMuted, R.id.folder_rule_muted)
        view.addView(TextView(this).apply {
            text = getString(R.string.folders_on_these_networks)
            setTextAppearance(R.style.TextAppearance_App_Caption)
            setTextColor(listLook.palette.muted)
            setPadding(0, px(R.dimen.space_s), 0, 0)
        })
        val onNetwork = networks.map { (network, label) -> network to tick(label, network in rules.networks) }
        fun chosenRules() = FolderRules(
            networks = onNetwork.filter { it.second.isChecked }.map { it.first },
            groupsOnly = groups.isChecked, unreadOnly = unread.isChecked, requests = requests.isChecked, excludeMuted = muted.isChecked,
        )

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (editing == null) getString(R.string.folders_new_folder) else getString(R.string.folders_edit_folder))
            .setView(ScrollView(this).apply { addView(view) })
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.media_save), null)
            .create()
        look.paintDialogContent(view)
        look.show(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { save ->
            fun refuse(message: String) {
                problem.text = message
                problem.visibility = View.VISIBLE
            }
            val wanted = name.text.toString().trim()
            FolderNames.problem(wanted, folders, editing?.id ?: 0)?.let { return@setOnClickListener refuse(it) }
            save.isEnabled = false
            Engine.call(this, { api ->
                val chosen = chosenRules()
                if (editing == null) {
                    api.createFolder(wanted, icon, chosen)
                } else {
                    api.renameFolder(editing.id, wanted, icon)
                    if (chosen != editing.rules) api.setFolderRules(editing.id, chosen)
                    0L
                }
            }) { result ->
                save.isEnabled = true
                result.fold({
                    dialog.dismiss()
                    refresh()
                }, { error ->
                    // The engine may know of a folder that this screen does not yet.
                    refuse(error.message?.takeIf { "exists" in it }?.let { "Another folder has that name." } ?: Halts.error(error).toString())
                    refresh()
                })
            }
        }
    }

    /** The chosen icon is filled with the accent; the others are outlined, and the choice is spoken as "Selected". */
    private fun paintChoice(view: View, chosen: Boolean) {
        val p = listLook.palette
        view.background = GradientDrawable().apply {
            cornerRadius = resources.getDimension(R.dimen.radius_m)
            setColor(if (chosen) p.accent else p.surface)
            setStroke(Math.max(1, resources.displayMetrics.density.toInt()), if (chosen) p.accent else p.outline)
        }
        if (view is ImageButton) view.setColorFilter(if (chosen) p.onAccent else p.onSurface) else (view as Button).setTextColor(if (chosen) p.onAccent else p.onSurface)
        (view as? Button)?.typeface = if (chosen) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        ViewCompat.setStateDescription(view, if (chosen) getString(R.string.folders_selected) else null)
    }

    companion object {
        fun intent(context: Context) = Intent(context, FolderEditorActivity::class.java)
    }
}
