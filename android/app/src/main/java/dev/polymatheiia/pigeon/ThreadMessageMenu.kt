package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The long-press menu of a message in a thread: the reactions the chat takes, then what can be done with the message.
 * Reply and edit are the composer's, so they are handed back; the rest is done here, on the network of the message.
 */
internal class ThreadMessageMenu(
    private val screen: ThemedActivity,
    private val fallbackNetwork: String,
    private val source: (EngineApi, Message) -> Source,
    private val showError: (Throwable?) -> Unit,
    private val refresh: () -> Unit,
    private val reply: (Message) -> Unit,
    private val edit: (Message) -> Unit,
) {
    /** An action goes to the network of the message it is on. */
    private fun act(message: Message, call: (Source) -> Unit) {
        showError(null)
        Engine.call(screen, { call(source(it, message)) }) { result ->
            result.onFailure { showError(it) }
            refresh()
        }
    }

    private fun react(message: Message, emoji: String) {
        if (MessageActions.toggle(message, emoji)) act(message) { it.unreact(message.id, emoji) } else act(message) { it.react(message.id, emoji) }
    }

    fun show(message: Message) {
        val items = MessageActions.items(message)
        val emoji = MessageActions.quick(message.actions)
        if (items.isEmpty() && emoji.isEmpty()) return
        val resources = screen.resources
        val box = LinearLayout(screen).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                // Narrow, so that six reactions and "more" are one row on a phone.
                resources.getDimensionPixelSize(R.dimen.space_s), resources.getDimensionPixelSize(R.dimen.space_l),
                resources.getDimensionPixelSize(R.dimen.space_s), resources.getDimensionPixelSize(R.dimen.space_s),
            )
        }
        val dialog = AlertDialog.Builder(screen).setView(box).create()
        if (emoji.isNotEmpty()) {
            // A row that wraps: at a large font or a narrow screen the reactions go on to a second line.
            val row = FlowRow(screen)
            for (e in emoji) row.addView(reactionCell(e, screen.getString(R.string.thread_react, e), "react") { dialog.dismiss(); react(message, e) })
            if (MessageActions.more(message.actions).isNotEmpty()) {
                row.addView(reactionCell("\u2026", screen.getString(R.string.thread_more_reactions), null) { dialog.dismiss(); showMoreReactions(message) })
            }
            box.addView(row)
        }
        for (item in items) {
            box.addView(
                Button(screen).apply {
                    text = when (item) {
                        MessageActions.Item.REPLY -> screen.getString(R.string.thread_reply)
                        MessageActions.Item.COPY -> screen.getString(R.string.thread_copy)
                        MessageActions.Item.EDIT -> screen.getString(R.string.folders_edit)
                        MessageActions.Item.UNSEND -> screen.getString(if (waits(message)) R.string.thread_remove else R.string.thread_unsend)
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        when (item) {
                            MessageActions.Item.REPLY -> reply(message)
                            MessageActions.Item.COPY -> copy(message.body)
                            MessageActions.Item.EDIT -> edit(message)
                            MessageActions.Item.UNSEND -> confirmUnsend(message)
                        }
                    }
                },
            )
        }
        screen.look.paintDialogContent(box)
        screen.look.show(dialog)
    }

    /** One emoji to tap: sized by the type scale, at least a finger wide and high, and reachable with a keyboard. */
    private fun reactionCell(text: String, description: String, tag: String?, onClick: () -> Unit) = TextView(screen).apply {
        this.text = text
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_emoji))
        gravity = android.view.Gravity.CENTER
        minWidth = resources.getDimensionPixelSize(R.dimen.touch_min)
        minHeight = resources.getDimensionPixelSize(R.dimen.touch_min)
        contentDescription = description
        this.tag = tag
        isFocusable = true
        background = Ui.ripple(null, screen.look.palette)
        setOnClickListener { onClick() }
    }

    private fun showMoreReactions(message: Message) {
        val all = MessageActions.more(message.actions)
        AlertDialog.Builder(screen)
            .setItems(all.toTypedArray()) { _, which -> react(message, all[which]) }
            .showThemed()
    }

    private fun copy(text: String) {
        val clip = android.content.ClipData.newPlainText("message", text)
        // Android 13 shows no preview of it then. By name: the constant is newer than the oldest Android here, and
        // keyboards read it on older ones too.
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        screen.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
    }

    /** Not at the network yet, so nobody has seen it. */
    private fun waits(message: Message) = message.status == "pending" || message.status == "failed"

    private fun confirmUnsend(message: Message) {
        val network = message.chat?.network ?: fallbackNetwork
        val leaves = if (Accounts.kindOf(network).let { it == NetworkKind.TELEGRAM || it == NetworkKind.INSTAGRAM }) screen.getString(R.string.thread_it_is_removed_for_everyone) else screen.getString(R.string.thread_everyone_sees_that_you_unsent)
        AlertDialog.Builder(screen)
            .setMessage(if (waits(message)) screen.getString(R.string.thread_remove_unsent_message) else screen.getString(R.string.thread_unsend_this_message, leaves))
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .setPositiveButton(screen.getString(if (waits(message)) R.string.thread_remove else R.string.thread_unsend)) { _, _ -> act(message) { it.unsend(message.id) } }
            .showThemed()
    }
}
