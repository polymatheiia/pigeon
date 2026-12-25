package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri

/** What an incoming call does: rings (sound, full screen), shows quietly, or is left to show as missed in the thread. */
enum class Ring { RING, QUIET, MISSED }

object RingPolicy {
    /**
     * A call from a chat the owner does not hear from (muted, snoozed, a request, archived, or not listed at all) does not
     * ring: it shows as a missed call in the thread when it ends. With Do Not Disturb on ([silenced]) it shows without
     * sound or full screen, so that it can still be declined.
     */
    fun decide(chat: Chat?, snoozed: Boolean, silenced: Boolean): Ring = when {
        chat == null || chat.muted || chat.request || chat.archived || snoozed -> Ring.MISSED
        silenced -> Ring.QUIET
        else -> Ring.RING
    }
}

private const val RING_CHANNEL = "calls"
private const val QUIET_CHANNEL = "calls_quiet"
private const val CALL = "call"

/** A call rings no longer than this: Telegram has given up on it by then. */
private const val RING_MS = 60_000L

private val RING_SPEC = LockScreen.Spec(RING_CHANNEL, "Calls", NotificationManager.IMPORTANCE_HIGH) {
    setSound(
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN).build(),
    )
    enableVibration(true)
    // Do Not Disturb is the owner's: the app does not ask to pass it.
    setBypassDnd(false)
}
private val QUIET_SPEC = LockScreen.Spec(QUIET_CHANNEL, "Quiet calls", NotificationManager.IMPORTANCE_LOW) { setSound(null, null); enableVibration(false) }

fun callUri(network: String, callID: String, video: Boolean): Uri =
    Uri.Builder().scheme("um").authority(CALL).appendPath(network).appendPath(callID).appendQueryParameter("video", if (video) "1" else "0").build()

/**
 * The ring of an incoming call, which the [Notifier] hands the "call" events of a source. Used on the main thread.
 * Nothing answers: the notification and the screen decline, or the call ends by itself.
 */
class CallRinger(private val context: Context, private val manager: NotificationManager) {
    /** Calls that ended before their ring was posted, so that a late post does not ring for nothing. */
    private val ended = mutableSetOf<String>()
    private var closed = false

    /** Whether Do Not Disturb is on. Tests replace it. */
    internal var silenced: () -> Boolean = { manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL }

    init {
        LockScreen.channel(context, manager, RING_SPEC, mayShowText = false)
        LockScreen.channel(context, manager, QUIET_SPEC, mayShowText = false)
    }

    fun onEvent(event: SourceEvent) {
        val id = event.messageID
        if (event.status == "ended") {
            ended.add(id)
            if (ended.size > MAX_ENDED) ended.remove(ended.first())
            cancel(event.key.network, id)
            return
        }
        if (event.status != "ringing") return
        Engine.read(context, { api -> look(api, event.key) }) { result ->
            if (closed || id in ended) return@read
            result.onSuccess { (chat, snoozed) ->
                when (RingPolicy.decide(chat, snoozed, silenced())) {
                    Ring.MISSED -> {}
                    Ring.QUIET -> post(event, chat!!.name, quiet = true)
                    Ring.RING -> post(event, chat!!.name, quiet = false)
                }
            }
        }
    }

    private fun look(api: EngineApi, key: ChatKey): Pair<Chat?, Boolean> {
        val inbox = Engine.inbox(api)
        val chat = runCatching { inbox.chatsOf(key.network) }.getOrNull()?.firstOrNull { it.key == key }
        val snoozed = key in inbox.organise().snoozed.filterValues { !it.second }.keys
        return chat to snoozed
    }

    private fun post(event: SourceEvent, name: String, quiet: Boolean) {
        val network = event.key.network
        val label = networkLabel(network)
        val channel = if (quiet) QUIET_SPEC.id else RING_SPEC.id
        val screen = PendingIntent.getActivity(
            context, 0, RingActivity.intent(context, network, event.messageID, name, event.video),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val decline = PendingIntent.getBroadcast(
            context, 0,
            Intent(context, CallDeclineReceiver::class.java).setData(callUri(network, event.messageID, event.video)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = context.getString(if (event.video) R.string.call_incoming_video else R.string.call_incoming_voice, label)
        val builder = LockScreen.protect(
            context, Notification.Builder(context, channel), channel, context.getString(R.string.call_incoming_public),
        )
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(name)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setTimeoutAfter(RING_MS)
            .setContentIntent(screen)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.call_decline), decline).build())
        LockScreen.quiet(context, builder, context.getString(R.string.call_incoming_public), quietNetworkLabel(network))
        if (!quiet) builder.setFullScreenIntent(screen, true)
        val notification = builder.build()
        if (!quiet) notification.flags = notification.flags or Notification.FLAG_INSISTENT
        manager.notify(tagOf(network, event.messageID), Notifier.CALL_NOTIFICATION, notification)
    }

    /** The text was turned off while a call showed: it names nobody either, and does not ring anew. */
    internal fun quieten(shown: Notifier.Active) {
        val network = notificationAddress(context, shown.tag)?.pathSegments?.firstOrNull() ?: return
        val builder = Notification.Builder.recoverBuilder(context, shown.notification).setOnlyAlertOnce(true)
        LockScreen.quiet(context, builder, context.getString(R.string.call_incoming_public), quietNetworkLabel(network))
        val notification = builder.build()
        notification.flags = shown.notification.flags or Notification.FLAG_ONLY_ALERT_ONCE
        manager.notify(shown.tag, shown.id, notification)
    }

    /** Takes the ring away: the call ended, or was declined. */
    fun cancel(network: String, callID: String) {
        manager.cancel(tagOf(network, callID), Notifier.CALL_NOTIFICATION)
    }

    fun close() {
        closed = true
    }

    private fun tagOf(network: String, callID: String) =
        notificationTag(context, callUri(network, callID, false).buildUpon().clearQuery().build())

    private companion object {
        const val MAX_ENDED = 50
    }
}

/** Declines the call of the notification's action: once, on the network that rang. */
class CallDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data?.takeIf { it.scheme == "um" && it.authority == CALL } ?: return
        val (network, callID) = uri.pathSegments.takeIf { it.size == 2 } ?: return
        val video = uri.getQueryParameter("video") == "1"
        async { finish ->
            declineCall(context, network, callID, video) { finish() }
        }
    }
}

/** Declines [callID] on [network], and takes its ring away once the network has been told (or has said it cannot be). */
internal fun declineCall(context: Context, network: String, callID: String, video: Boolean, done: (Result<Unit>) -> Unit) {
    Engine.call(context, { api ->
        val control = Engine.inbox(api).source(network).calls ?: throw UnsupportedOperationException("This network has no calls here")
        control.decline(callID, video)
    }) { result ->
        Engine.notifier?.calls?.cancel(network, callID)
        done(result)
    }
}
