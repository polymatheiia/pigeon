package dev.quemachine.unifiedmessenger

import android.app.AlertDialog
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A scheduled message, with the name of the chat it goes to and the network's name. */
class ScheduledRow(val message: ScheduledMessage, val chatName: String, val label: String)

/** The scheduled messages of every network: each can be edited, moved, cancelled or sent now. */
class ScheduledActivity : Screen<List<ScheduledRow>>() {
    private lateinit var adapter: ArrayAdapter<ScheduledRow>

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.scheduled)
        adapter = object : ArrayAdapter<ScheduledRow>(this, 0) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = getItem(position)!!
                val p = Look.of(context).palette
                val view = convertView as? TextView ?: TextView(context).apply {
                    setTextAppearance(R.style.TextAppearance_App_Body)
                    minimumHeight = resources.getDimensionPixelSize(R.dimen.row_min_height)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    val h = resources.getDimensionPixelSize(R.dimen.space_l)
                    val v = resources.getDimensionPixelSize(R.dimen.space_m)
                    setPaddingRelative(h, v, h, v)
                }
                view.setTextColor(p.onSurface)
                view.text = describe(row)
                return view
            }
        }
        findViewById<ListView>(R.id.scheduled).apply {
            this.adapter = this@ScheduledActivity.adapter
            setOnItemClickListener { _, _, position, _ -> choose(this@ScheduledActivity.adapter.getItem(position)!!) }
        }
    }

    private fun describe(row: ScheduledRow): CharSequence {
        val time = Times.dayClock(row.message.sendAtMS, java.util.TimeZone.getDefault(), Locale.getDefault(), Times.hour24(this))
        val state = when (row.message.state) {
            ScheduleState.SCHEDULED -> time
            ScheduleState.SENDING -> "sending"
            ScheduleState.LATE ->
                if (row.message.restored) "restored, was due $time: ${row.message.detail.removePrefix(RESTORED)}"
                else "not sent, was due $time: ${row.message.detail}"
            ScheduleState.FAILED -> "not sent: ${row.message.detail}"
            ScheduleState.UNKNOWN -> "may not have gone, due $time"
        }
        val head = "${row.chatName.ifEmpty { UNNAMED }} on ${row.label}"
        return android.text.SpannableString("$head\n$state\n${row.message.body}").apply {
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, head.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    override fun load(inbox: Inbox, halted: String): List<ScheduledRow> {
        val rows = mutableListOf<ScheduledRow>()
        for (source in inbox.sources) {
            val messages = runCatching { source.schedules?.scheduled().orEmpty() }.getOrDefault(emptyList())
            if (messages.isEmpty()) continue
            val names = runCatching { inbox.chatsOf(source.network).associate { it.key to it.name } }.getOrDefault(emptyMap())
            messages.mapTo(rows) { ScheduledRow(it, names[it.key].orEmpty(), source.label) }
        }
        return rows.sortedBy { it.message.sendAtMS }
    }

    override fun show(data: List<ScheduledRow>) {
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(data)
        adapter.notifyDataSetChanged()
        findViewById<View>(R.id.scheduled_empty).visibility = if (data.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun choose(row: ScheduledRow) {
        val mayHaveGone = row.message.state == ScheduleState.UNKNOWN || row.message.state == ScheduleState.SENDING
        val items = if (mayHaveGone) arrayOf("Delete") else arrayOf("Edit", "Move", "Send now", "Delete")
        AlertDialog.Builder(this).setItems(items) { _, which ->
            when (items[which]) {
                "Edit" -> edit(row)
                "Move" -> TimePick.pick(this, "Send at") { at -> act(row) { it.moveScheduled(row.message.id, at) } }
                "Send now" -> act(row) { it.sendScheduledNow(row.message.id) }
                "Delete" -> confirmDelete(row)
            }
        }.showThemed()
    }

    /** Deleting cannot be undone: it is asked once, with the words of what is lost. */
    private fun confirmDelete(row: ScheduledRow) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.thread_delete_this_scheduled_message_it))
            .setNegativeButton(getString(R.string.thread_keep), null)
            .setPositiveButton(getString(R.string.delete_request)) { _, _ -> act(row) { it.cancelScheduled(row.message.id) } }
            .showThemed()
    }

    private fun edit(row: ScheduledRow) {
        val input = EditText(this).apply { setText(row.message.body) }
        val box = android.widget.FrameLayout(this).apply {
            val side = resources.getDimensionPixelSize(R.dimen.space_l)
            setPadding(side, side, side, 0)
            addView(Ui.labelled(this@ScheduledActivity, getString(R.string.hint_text), input))
        }
        look.paintDialogContent(box)
        AlertDialog.Builder(this).setView(box).setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.media_save)) { _, _ ->
                val text = input.text.toString()
                act(row) { it.editScheduled(row.message.id, text) }
            }.showThemed()
    }

    /** One call to the network's source; the list is loaded again whether it worked or not. */
    private fun act(row: ScheduledRow, call: (Schedulable) -> Unit) {
        showError(null)
        Engine.call(this, { api -> call(Engine.inbox(api).source(row.message.key.network).scheduler()) }) { result ->
            result.onFailure(::showError)
            refresh()
        }
    }
}
