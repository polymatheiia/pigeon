package dev.quemachine.unifiedmessenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import dev.quemachine.unifiedmessenger.mobile.Listener
import dev.quemachine.unifiedmessenger.mobile.Mobile
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Keeps the process, and so the connection, alive while the app is not shown. */
class EngineService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel("engine", "Connection", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = notification(this, channel.id)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
        Engine.call(this, {}) {}
        // Reminders and scheduled sends are due at a time: see them now, after a boot or a kill, and then now and then.
        DueWork.startTicker(this)
        // Started again after a kill. The engine's connect limit holds back a loop.
        return START_STICKY
    }

    companion object {
        /** The standing notification: a tap on it opens the app. */
        internal fun notification(context: Context, channelId: String): Notification = Notification.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.notify_unified_messenger_is_running))
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    context, 0, Intent(context, ChatListActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }
}
