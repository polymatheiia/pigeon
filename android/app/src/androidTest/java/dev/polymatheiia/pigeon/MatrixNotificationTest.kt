package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Notifications of a Matrix account, through the app's own notifier and reply. */
class MatrixNotificationTest {
    @get:Rule val permission = notifications()

    private val matrix = FakeMatrix()
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before fun signIn() {
        manager.cancelAll()
        AppSettings(context).lockedNotificationText = true
        MatrixAccounts.useForTests { _, _, _ -> matrix }
        useFake(FakeEngineApi())
        matrix.roomsNow.add(matrixRoom("!a").copy(unread = true))
        matrix.timelines["!a"] = mutableListOf(matrixItem("\$1", "hello there"))
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        Engine.addAccount(context, "matrix")
    }

    @After fun clean() {
        runCatching { Engine.logOut(context, "matrix") }
        Engine.reset()
        MatrixAccounts.useForTests(null)
        AppSettings(context).clear()
        manager.cancelAll()
    }

    private fun posted(): Notification = eventually { manager.activeNotifications.single { it.id == Notifier.CHAT_NOTIFICATION }.notification }

    private fun lines(notification: Notification) =
        Notification.MessagingStyle.Message.getMessagesFromBundleArray(notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES, android.os.Parcelable::class.java))
            .map { it.text.toString() }

    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single { it.remoteInputs != null }
        val filled = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence("reply", text) })
        action.actionIntent.send(context, 0, filled)
    }

    /** Each open timeline holds listeners and memory: what nobody is told about opens none. */
    @Test fun aQuietNotificationOpensNoTimeline() {
        matrix.roomsNow.add(matrixRoom("!m", "Muted", muted = true))
        matrix.timelines["!m"] = mutableListOf(matrixItem("\$3", "quiet"))
        matrix.listener.roomsChanged()
        engineIdle()
        matrix.opened.clear()
        matrix.listener.notification("!m", "\$3")
        Thread.sleep(1000)
        engineIdle()
        assertEquals(emptySet<String>(), matrix.opened)
    }

    /** The SDK tells of a notification before its room list has caught up with the same sync. */
    @Test fun aNotificationThatComesBeforeTheRoomListIsStillShown() {
        matrix.timelines["!b"] = mutableListOf(matrixItem("\$2", "from a room not listed yet"))
        matrix.unlisted.add(matrixRoom("!b", "Bea"))
        matrix.listener.notification("!b", "\$2")
        eventually { assertEquals(listOf("from a room not listed yet"), lines(posted())) }
        // The list arrives, and still says nothing is unread: the notification stays.
        matrix.roomsNow.add(matrixRoom("!b", "Bea"))
        matrix.listener.roomsChanged()
        engineIdle()
        assertEquals(listOf("from a room not listed yet"), lines(posted()))
    }

    /** What the SDK returns an ID for is at the server: there is no copy of it in the timeline to look for yet. */
    @Test fun aReplyFromANotificationCountsAsSent() {
        matrix.listener.notification("!a", "\$1")
        reply(posted(), "yo back")
        // Sent: the notification goes. One that may not have been sent stays, and says so.
        eventually { assertEquals(emptyList<String>(), manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }.flatMap { lines(it.notification) }) }
        assertEquals(1, matrix.sent.size)
    }
}
