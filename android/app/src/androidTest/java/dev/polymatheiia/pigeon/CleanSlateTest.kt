package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.Description

class CleanSlateTest {
    @get:Rule
    val permission = notifications()

    /**
     * Not putSetting: that also waits for this process's resources to show the font scale, which a process with no
     * screen open may take long to be told (it failed in full runs). This test reads the setting, not a screen.
     */
    private fun shellPut(value: String) = keepSetting("system", "font_scale", value)

    @Test
    fun aSettingThatWasNeverWrittenIsNormalAndOneThatWasChangedIsFound() {
        // Read in-process, with no shell: an unset value is the default, which is the normal one.
        // putSetting waits until the shell and the resources show the value; the in-process read is a cache of its own
        // that the system updates a moment later, so it is waited for too.
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
        try {
            shellPut("1.3")
            eventually { assertEquals("1.3", CleanSlate.dirtySystem().toMap()["font_scale"]) }
        } finally {
            shellPut("1.0")
        }
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
    }

    /** A summary left without chats for three seconds is taken away by Android, which then drops the next ones too. */
    @Test
    fun aGroupSummaryGoesWithTheLastTestsChats() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, CHANNEL, NotificationManager.IMPORTANCE_LOW))
        val both = setOf(Notifier.CHAT_NOTIFICATION, Notifier.SUMMARY)
        // The connection's own notification may still be there from the test before.
        fun shown() = manager.activeNotifications.map { it.id }.toSet() intersect both
        fun one() = Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat).setGroup(CHANNEL)
        try {
            manager.notify("a", Notifier.CHAT_NOTIFICATION, one().build())
            manager.notify(Notifier.SUMMARY, one().setGroupSummary(true).build())
            eventually { assertEquals(both, shown()) }
            CleanSlate().testStarted(Description.createTestDescription(CleanSlateTest::class.java, "next"))
            // Not eventually: after three seconds Android would have done it.
            SystemClock.sleep(1000)
            assertEquals(emptySet<Int>(), shown())
        } finally {
            manager.cancelAll()
            manager.deleteNotificationChannel(CHANNEL)
        }
    }

    private companion object {
        const val CHANNEL = "clean-slate-test"
    }
}
