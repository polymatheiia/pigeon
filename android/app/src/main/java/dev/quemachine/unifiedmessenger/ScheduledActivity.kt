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
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(TextView(this).apply { id = R.id.error; visibility = View.GONE })
        column.addView(TextView(this).apply { text = "Scheduled messages"; textSize = 20f; setPadding(24, 24, 24, 24) })
        column.addView(TextView(this).apply { id = R.id.scheduled_empty; text = "Nothing is scheduled."; setPadding(24, 0, 24, 0) })
        adapter = object : ArrayAdapter<ScheduledRow>(this, 0) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = getItem(position)!!
                val view = convertView as? TextView ?: TextView(context).apply { setPadding(24, 24, 24, 24) }
                view.text = describe(row)
                return view
            }
        }
        column.addView(
            ListView(this).apply {
                id = R.id.scheduled
                this.adapter = this@ScheduledActivity.adapter
                setOnItemClickListener { _, _, position, _ -> choose(this@ScheduledActivity.adapter.getItem(position)!!) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        content(column)
    }

    private fun describe(row: ScheduledRow): String {
        val time = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(row.message.sendAtMS))
        val state = when (row.message.state) {
            ScheduleState.SCHEDULED -> time
            ScheduleState.SENDING -> "sending"
            ScheduleState.LATE -> "not sent, was due $time: ${row.message.detail}"
            ScheduleState.FAILED -> "not sent: ${row.message.detail}"
            ScheduleState.UNKNOWN -> "may not have gone, due $time"
        }
        return "${row.chatName.ifEmpty { UNNAMED }} on ${row.label}\n$state\n${row.message.body}"
    }

    override fun load(api: EngineApi, halted: String): List<ScheduledRow> {
        val inbox = Engine.inbox(api)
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
                "Delete" -> act(row) { it.cancelScheduled(row.message.id) }
            }
        }.showThemed()
    }

    private fun edit(row: ScheduledRow) {
        val input = EditText(this).apply { setText(row.message.body) }
        AlertDialog.Builder(this).setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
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
