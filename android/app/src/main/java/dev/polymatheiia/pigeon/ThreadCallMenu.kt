package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * The Call button of a thread. It asks which of the person's networks to call on, like a phone with two SIMs, unless the
 * person is on one network or the owner asked for a network to be used always. The call itself happens in the official app.
 */
internal class ThreadCallMenu(
    private val screen: ThemedActivity,
    /** The person of the thread, 0 for the thread of one chat. */
    private val person: Long,
    private val chats: () -> List<Chat>,
    private val labels: () -> Map<String, String>,
    private val showError: (Throwable?) -> Unit,
) {
    private val choices = CallChoices(screen)

    private fun options() = CallTargets.options(screen, chats(), labels())

    private fun remembered(options: List<CallOption>) =
        person.takeIf { it != 0L }?.let { choices.get(it) }?.let { network -> options.firstOrNull { it.network == network && it.installed } }

    /** What the icon button says to a screen reader and as its tooltip, and whether it is shown at all. */
    fun bind(button: View) {
        val options = options()
        button.visibility = if (options.isEmpty()) View.GONE else View.VISIBLE
        val chosen = remembered(options)
        val words = if (chosen != null) screen.getString(R.string.call_on, chosen.label) else screen.getString(R.string.call)
        button.contentDescription = words
        button.tooltipText = words
    }

    /** What the thread's menu adds: asking again, once a network was chosen for good. */
    fun menuItems(): List<Pair<String, () -> Unit>> =
        if (remembered(options()) != null) listOf(screen.getString(R.string.call_ask_again) to { choices.forget(person); (screen.findViewById<View>(R.id.call))?.let(::bind) }) else emptyList()

    fun press() {
        showError(null)
        val options = options()
        if (options.isEmpty()) return
        val chosen = remembered(options) ?: options.singleOrNull()
        if (chosen != null) open(chosen) else ask(options)
    }

    private fun open(option: CallOption) {
        val intent = option.intent
        if (intent == null) {
            showError(IllegalStateException(screen.getString(R.string.call_not_installed, option.label)))
            return
        }
        try {
            ThreadActivity.startLink(screen, intent)
        } catch (e: ActivityNotFoundException) {
            showError(IllegalStateException(screen.getString(R.string.call_not_installed, option.label)))
        }
    }

    private fun ask(options: List<CallOption>) {
        val list = ListView(screen).apply {
            id = R.id.call_options
            adapter = OptionAdapter(screen, options)
        }
        val remember = CheckBox(screen).apply {
            id = R.id.call_remember
            text = screen.getString(R.string.call_remember)
            visibility = if (person != 0L) View.VISIBLE else View.GONE
        }
        val box = LinearLayout(screen).apply {
            orientation = LinearLayout.VERTICAL
            addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(remember, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL })
        }
        screen.look.paintDialogContent(box)
        val dialog = AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.call_on_title))
            .setView(box)
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .showThemed()
        list.setOnItemClickListener { _, _, position, _ ->
            val option = options[position]
            if (!option.installed) return@setOnItemClickListener
            if (remember.isChecked && person != 0L) choices.set(person, option.network)
            dialog.dismiss()
            screen.findViewById<View>(R.id.call)?.let(::bind)
            open(option)
        }
    }

    /** One row for each network: the app's icon and name. A row for an app that is not there says so in words and cannot be picked. */
    private class OptionAdapter(private val screen: ThemedActivity, private val options: List<CallOption>) :
        ArrayAdapter<CallOption>(screen, android.R.layout.simple_list_item_1, options) {
        override fun areAllItemsEnabled() = options.all { it.installed }
        override fun isEnabled(position: Int) = options[position].installed

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val option = options[position]
            val row = (convertView as? TextView) ?: TextView(screen)
            row.text = if (option.installed) option.label else screen.getString(R.string.call_row_not_installed, option.label)
            val size = Ui.dp(screen, 32)
            val icon: Drawable? = (if (option.installed) runCatching { screen.packageManager.getApplicationIcon(option.packageName) }.getOrNull() else null)
                ?: screen.getDrawable(R.drawable.ic_call)?.mutate()?.also { it.setTint(screen.look.palette.onSurface) }
            icon?.setBounds(0, 0, size, size)
            row.setCompoundDrawablesRelative(icon, null, null, null)
            row.compoundDrawablePadding = Ui.dp(screen, 12)
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.minimumHeight = Ui.dp(screen, 56)
            row.setPaddingRelative(Ui.dp(screen, 16), 0, Ui.dp(screen, 16), 0)
            centreWords(row)
            row.setTextColor(screen.look.palette.let { if (option.installed) it.onSurface else it.muted })
            row.alpha = if (option.installed) 1f else 0.6f
            row.isEnabled = option.installed
            return row
        }
    }
}
