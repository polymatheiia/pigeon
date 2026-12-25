package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A time the owner can pick for a snooze or a scheduled message. */
data class TimeChoice(val label: String, val atMS: Long)

object SnoozeTimes {
    /**
     * Later today (three hours on, if that is still today), tonight (20:00, if it is at least two hours away),
     * tomorrow morning (08:00) and next week (08:00 on the next Monday, never today).
     */
    fun choices(nowMS: Long, zone: TimeZone = TimeZone.getDefault()): List<TimeChoice> {
        fun at(daysAhead: Int, hour: Int) = Calendar.getInstance(zone).apply {
            timeInMillis = nowMS
            add(Calendar.DAY_OF_YEAR, daysAhead)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val today = Calendar.getInstance(zone).apply { timeInMillis = nowMS }
        val later = nowMS + 3 * 60 * 60 * 1000
        val laterDay = Calendar.getInstance(zone).apply { timeInMillis = later }
        val sameDay = laterDay.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR) &&
            laterDay.get(Calendar.YEAR) == today.get(Calendar.YEAR)
        val tonight = at(0, 20).timeInMillis
        val untilMonday = (Calendar.MONDAY - today.get(Calendar.DAY_OF_WEEK) + 7) % 7
        return buildList {
            if (sameDay) add(TimeChoice("Later today", later))
            if (tonight - nowMS >= 2 * 60 * 60 * 1000) add(TimeChoice("Tonight", tonight))
            add(TimeChoice("Tomorrow morning", at(1, 8).timeInMillis))
            add(TimeChoice("Next week", at(if (untilMonday == 0) 7 else untilMonday, 8).timeInMillis))
        }
    }
}

/** Asks for a time: the choices, or a date and a time of the owner's own. Tests put a hook in [picker]. */
object TimePick {
    var picker: (Activity, String, (Long) -> Unit) -> Unit = ::dialogs

    fun pick(activity: Activity, title: String, done: (Long) -> Unit) = picker(activity, title, done)

    private fun dialogs(activity: Activity, title: String, done: (Long) -> Unit) {
        val choices = SnoozeTimes.choices(System.currentTimeMillis())
        val labels = choices.map { "${it.label} (${Times.weekdayClock(it.atMS, java.util.TimeZone.getDefault(), Locale.getDefault(), Times.hour24(activity))})" } +
            "Pick a time"
        AlertDialog.Builder(activity).setTitle(title).setItems(labels.toTypedArray()) { _, which ->
            if (which < choices.size) done(choices[which].atMS) else custom(activity, done)
        }.showThemed()
    }

    private fun custom(activity: Activity, done: (Long) -> Unit) {
        val now = Calendar.getInstance()
        fun show(dialog: android.app.Dialog) = (activity as? ThemedActivity)?.showTracked(dialog) ?: dialog.show()
        show(DatePickerDialog(activity, { _, year, month, day ->
            show(TimePickerDialog(activity, { _, hour, minute ->
                done(Calendar.getInstance().apply { set(year, month, day, hour, minute, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis)
            }, now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), android.text.format.DateFormat.is24HourFormat(activity)))
        }, now.get(Calendar.YEAR), now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH)))
    }
}

/** A message that went out ends the snooze of its chat and of the person's other chats, with no reminder. */
fun Inbox.sent(key: ChatKey) {
    runCatching {
        val snoozed = organise().snoozed
        // Snoozing a person snoozes each of their chats, so a message to one of them ends the snooze of all.
        val chats = registry?.let { api -> rows(api).first.firstOrNull { row -> row.members.any { it.key == key } } }
            ?.members?.map { it.key }.orEmpty()
        for (chat in (chats + key).distinct()) if (snoozed.containsKey(chat)) runCatching { unsnooze(chat) }
    }
}

/** The app's side of timers: reminders, scheduled sends, and what the owner is told when one cannot go. */
object DueWork {
    /** Arms the alarm for a time, in unix milliseconds. Tests put a recorder here. */
    var arm: (Context, Long) -> Unit = ::armAlarm
    var disarm: (Context) -> Unit = ::disarmAlarm
    private const val TICK_MS = 30_000L
    private var ticking = false
    private val main = Handler(Looper.getMainLooper())

    /** Runs now and then while the process lives, which the foreground service keeps up. */
    fun startTicker(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (ticking) return
            ticking = true
        }
        main.post(object : Runnable {
            override fun run() {
                run(app)
                main.postDelayed(this, TICK_MS)
            }
        })
    }

    fun stopTicker() {
        synchronized(this) { ticking = false }
        main.removeCallbacksAndMessages(null)
    }

    /** Shows the reminders that are due, sends the scheduled messages that are due, tells of those that cannot go, and sets the next alarm. */
    fun run(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        Engine.call(app, { api ->
            val inbox = Engine.inbox(api)
            val notifier = OrganiseNotifier(app)
            val due = runCatching { parseChatKeys(api.dueReminders()) }.getOrDefault(emptyList())
            if (due.isNotEmpty()) {
                val names = inbox.chats().first.associate { it.key to it.name }
                for (key in due) {
                    // Shown first, then marked: a crash between them shows it twice rather than never.
                    notifier.reminder(key, names[key].orEmpty())
                    runCatching { api.reminded(key.network, key.id) }
                }
            }
            for (source in inbox.sources) runCatching { source.schedules?.runDue() }
            for (source in inbox.sources) {
                for (message in runCatching { source.schedules?.scheduledNotices().orEmpty() }.getOrDefault(emptyList())) {
                    val name = runCatching { inbox.chatsOf(source.network).firstOrNull { it.key == message.key }?.name }.getOrNull().orEmpty()
                    notifier.waiting(message, name, source.label)
                    runCatching { source.schedules?.scheduledNoticed(message.id) }
                }
            }
            val next = (listOf(api.nextDueMS()) + inbox.sources.map { runCatching { it.schedules?.nextDueMS() ?: 0 }.getOrDefault(0) })
                .filter { it > 0 }.minOrNull()
            next
        }) { result ->
            result.fold({ next -> if (next == null) disarm(app) else arm(app, next) }, {
                // Only the kind of error: what failed may name a chat or hold text.
                android.util.Log.w("DueWork", "A timer run failed: ${it.javaClass.name}")
            })
            done()
        }
    }

    private fun pending(context: Context) = PendingIntent.getBroadcast(
        context, 0, Intent(context, DueAlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun armAlarm(context: Context, atMS: Long) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val exact = android.os.Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()
        if (exact) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMS, pending(context))
        else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMS, pending(context))
    }

    private fun disarmAlarm(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(pending(context))
    }
}

/** Wakes the app at the next reminder or scheduled send. */
class DueAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        async { finish ->
            // From the background this can be refused (API 31 and later); the due work runs all the same.
            runCatching { context.startForegroundService(Intent(context, EngineService::class.java)) }
            DueWork.run(context) { finish() }
        }
    }
}

private const val REMINDERS = "reminders"
private const val SCHEDULED = "scheduled"
private const val REMINDER_NOTIFICATION = 5
private const val SCHEDULED_NOTIFICATION = 6
const val SCHEDULED_ACTION = "scheduled_action"

private fun scheduledTag(context: Context, id: String) =
    notificationTag(context, Uri.Builder().scheme("um").authority("scheduled").appendPath(id).build())

/** Says that a snooze ended, and that a scheduled message waits. */
class OrganiseNotifier(private val context: Context) {
    companion object {
        internal val IDS = setOf(REMINDER_NOTIFICATION, SCHEDULED_NOTIFICATION)

        private const val NETWORK = "network"

        /**
         * True if a shown notification is a reminder or a scheduled message's notice of [network]. A notice that an
         * earlier version posted does not say whose it is, and counts too. A call, which has a reminder's number, does not.
         */
        internal fun isOf(context: Context, shown: Notifier.Active, network: String): Boolean {
            if (shown.id !in IDS) return false
            val address = notificationAddress(context, shown.tag) ?: return false
            return when (address.authority) {
                "chat" -> chatKey(address)?.network == network
                "scheduled" -> shown.notification.extras.getString(NETWORK).let { it == null || it == network }
                else -> false
            }
        }
    }

    private val manager = context.getSystemService(NotificationManager::class.java)

    private val reminders = LockScreen.Spec(REMINDERS, "Reminders", NotificationManager.IMPORTANCE_HIGH)
    private val scheduled = LockScreen.Spec(SCHEDULED, "Scheduled messages", NotificationManager.IMPORTANCE_HIGH)

    init {
        LockScreen.channel(context, manager, reminders, mayShowText = false)
        LockScreen.channel(context, manager, scheduled, mayShowText = false)
    }

    /** The snooze is over: once, and even for a muted chat, because it was asked for. */
    fun reminder(key: ChatKey, name: String) {
        val title = name.ifEmpty { UNNAMED }
        val channel = LockScreen.channel(context, manager, reminders)
        manager.notify(
            notificationTag(context, chatUri(key)), REMINDER_NOTIFICATION,
            LockScreen.quiet(context, LockScreen.protect(context, Notification.Builder(context, channel), channel, context.getString(R.string.notify_reminder))
                .setSmallIcon(R.drawable.ic_stat_pigeon)
                .setContentTitle(title)
                .setContentText(context.getString(R.string.notify_you_asked_to_be_reminded))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        context, 0, ThreadActivity.intent(context, key, name).setData(chatUri(key)),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                ), context.getString(R.string.notify_reminder), quietNetworkLabel(key.network))
                .build(),
        )
    }

    /** A scheduled message that did not go and waits for the owner. */
    fun waiting(message: ScheduledMessage, chatName: String, label: String) {
        val text = when (message.state) {
            ScheduleState.UNKNOWN -> context.getString(R.string.notify_it_may_not_have_gone)
            ScheduleState.FAILED -> context.getString(R.string.notify_not_sent2, message.detail)
            ScheduleState.LATE -> if (message.restored) context.getString(R.string.notify_restored_from_a_backup, message.detail.removePrefix(RESTORED)) else "Not sent: ${message.detail.ifEmpty { "too late" }}"
            else -> "Not sent: ${message.detail.ifEmpty { "too late" }}"
        }
        val resendable = message.state == ScheduleState.LATE || message.state == ScheduleState.FAILED
        val channel = LockScreen.channel(context, manager, scheduled)
        val builder = LockScreen.protect(context, Notification.Builder(context, channel), channel, context.getString(R.string.notify_a_scheduled_message_was_not))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Scheduled message to ${chatName.ifEmpty { UNNAMED }} on $label")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, Intent(context, ScheduledActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        // A quiet notification has no actions: a tap opens the list.
        val quiet = AppSettings(context).quietNotifications
        if (resendable && !quiet) {
            builder.addAction(action(message, "send", context.getString(R.string.notify_send_now)))
            builder.addAction(action(message, "move", context.getString(R.string.notify_move)))
        }
        if (!quiet) builder.addAction(action(message, "delete", context.getString(R.string.delete_request)))
        LockScreen.quiet(context, builder, context.getString(R.string.notify_a_scheduled_message_was_not), quietNetworkLabel(message.key.network, label))
        // Its address does not say the network, which a log out has to know.
        builder.addExtras(Bundle().apply { putString(NETWORK, message.key.network) })
        manager.notify(scheduledTag(context, message.id), SCHEDULED_NOTIFICATION, builder.build())
    }

    private fun action(message: ScheduledMessage, what: String, title: String): Notification.Action {
        val data = Uri.Builder().scheme("um").authority("scheduled").appendPath(message.key.network).appendPath(message.id)
            .appendPath(what).build()
        val intent = if (what == "move") {
            PendingIntent.getActivity(
                context, 0, Intent(context, ScheduledActivity::class.java).setData(data),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        } else {
            PendingIntent.getBroadcast(
                context, 0, Intent(context, ScheduledActionReceiver::class.java).setData(data),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        return Notification.Action.Builder(null, title, intent).build()
    }
}

/** Sends a late scheduled message now, or deletes it, because the owner tapped on its notification. */
class ScheduledActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data?.takeIf { it.scheme == "um" && it.authority == "scheduled" } ?: return
        val (network, id, what) = data.pathSegments.takeIf { it.size == 3 } ?: return
        async { finish -> act(context, network, id, what, finish) }
    }

    private fun act(context: Context, network: String, id: String, what: String, finish: () -> Unit) {
        Engine.call(context, { api ->
            val source = Engine.inbox(api).source(network)
            when (what) {
                "send" -> source.scheduler().sendScheduledNow(id)
                "delete" -> source.scheduler().cancelScheduled(id)
            }
        }) { result ->
            val manager = context.getSystemService(NotificationManager::class.java)
            val tag = scheduledTag(context, id)
            result.fold({ manager.cancel(tag, SCHEDULED_NOTIFICATION) }, { error ->
                // Still there, with the reason, so that the owner can try again or choose another way out.
                manager.activeNotifications.firstOrNull { it.id == SCHEDULED_NOTIFICATION && it.tag == tag }?.let { shown ->
                    val why = "Not done: ${error.message ?: error}"
                    manager.notify(
                        tag, SCHEDULED_NOTIFICATION,
                        Notification.Builder.recoverBuilder(context, shown.notification)
                            .setContentText(why).setStyle(Notification.BigTextStyle().bigText(why)).build(),
                    )
                }
            })
            finish()
        }
    }
}
