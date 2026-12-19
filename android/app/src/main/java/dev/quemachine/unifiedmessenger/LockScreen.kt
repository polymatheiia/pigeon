package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * What a notification shows while the phone is locked. By default only that something came: the sender and the
 * text are for the unlocked phone. The owner can ask (Settings) for the text on the lock screen; that is a second
 * channel, because a channel's lock-screen setting wins over a notification's and cannot be changed once made.
 */
object LockScreen {
    class Spec(val id: String, val name: String, val importance: Int, val configure: NotificationChannel.() -> Unit = {})

    private const val TEXT = "_text"

    /** The channel to post to; makes it first. [priv] is always made, the text twin only once the owner asks. */
    fun channel(context: Context, manager: NotificationManager, spec: Spec, mayShowText: Boolean = true): String {
        manager.createNotificationChannel(make(spec, spec.id, spec.name, Notification.VISIBILITY_PRIVATE))
        if (!mayShowText || !AppSettings(context).lockScreenText) return spec.id
        manager.createNotificationChannel(make(spec, spec.id + TEXT, spec.name + ", text on the lock screen", Notification.VISIBILITY_PUBLIC))
        return spec.id + TEXT
    }

    private fun make(spec: Spec, id: String, name: String, visibility: Int) =
        NotificationChannel(id, name, spec.importance).apply {
            spec.configure(this)
            lockscreenVisibility = visibility
        }

    /** Makes a notification private, with a public version that says nothing about who or what, unless the channel shows text. */
    fun protect(context: Context, builder: Notification.Builder, channelId: String, publicTitle: String = "New message"): Notification.Builder {
        builder.setLocalOnly(true)
        if (channelId.endsWith(TEXT)) return builder.setVisibility(Notification.VISIBILITY_PUBLIC)
        val public = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(publicTitle)
            .build()
        return builder.setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
    }
}
