package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private const val BOB = "um://chat/messenger/c1"
private const val DAN = "um://chat/messenger/c2"
private const val CAROL = "um://chat/fake/c1"

class NotificationTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        addChat("c2", "Dan Example")
    }

    @Before
    fun start() {
        showTextInNotifications()
        useFake(fake)
        manager.cancelAll()
        // Not the service's own, which cannot be cancelled.
        eventually { assertEquals(0, posted().size + summaries()) }
        // Android sheds posts above 5 a second, and counts across tests.
        SystemClock.sleep(1000)
        openEngine()
    }

    /** A barrier: the engine's threads and the main queue have run everything given to them so far. */
    private fun quiet() {
        engineIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun posted() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
    private fun tags() = posted().map { addressOfTag(it.tag) }.sorted()
    private fun summaries() = manager.activeNotifications.count { it.id == Notifier.SUMMARY }
    private fun expect(vararg tags: String) = eventually { assertEquals(tags.toList(), tags()) }

    private fun thread() =
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    @Test
    fun postsSenderAndText() {
        fake.deliver("c1", "m1", "hello there", 1000)
        expect(BOB)

        val notification = posted().single().notification
        assertEquals("Bob", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("hello there", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("messages", notification.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("messages").importance)
        assertTrue(notification.contentIntent.isImmutable)
        assertTrue(notification.contentIntent.isActivity)
        eventually { assertEquals(1, summaries()) }
    }

    @Test
    fun theLockScreenShowsNoTextByDefault() {
        fake.deliver("c1", "m1", "secret plan", 1000)
        expect(BOB)

        val notification = posted().single().notification
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        val public = notification.publicVersion
        assertTrue("a public version", public != null)
        val shown = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_CONVERSATION_TITLE, Notification.EXTRA_MESSAGES)
            .joinToString(" ") { public!!.extras.get(it)?.toString() ?: "" }
        assertTrue(shown, !shown.contains("secret") && !shown.contains("Bob"))
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("messages").importance)
        // Typing a reply is a way in too: it asks for the unlock.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            assertTrue(notification.actions.single { it.remoteInputs != null }.isAuthenticationRequired)
        }
    }

    @Test
    fun theOwnerCanAskForTheTextOnTheLockScreen() {
        AppSettings(context).lockScreenText = true
        try {
            fake.deliver("c1", "m1", "secret plan", 1000)
            expect(BOB)
            val notification = posted().single().notification
            assertEquals("messages_text", notification.channelId)
            assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
            assertEquals(null, notification.publicVersion)
            assertEquals("secret plan", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        } finally {
            AppSettings(context).clear()
        }
    }

    @Test
    fun remindersAndScheduledMessagesAreHiddenOnTheLockScreenToo() {
        val organise = OrganiseNotifier(context)
        organise.reminder(ChatKey("messenger", "c1"), "Bob Example")
        organise.waiting(ScheduledMessage(ChatKey("messenger", "c1"), "s1", "private words", 1000, ScheduleState.LATE, "too late"), "Bob Example", "Messenger")
        eventually {
            val shown = manager.activeNotifications.filter { it.id == 5 || it.id == 6 }
            assertEquals(2, shown.size)
            for (it in shown) {
                assertEquals(Notification.VISIBILITY_PRIVATE, it.notification.visibility)
                val public = it.notification.publicVersion
                assertTrue(public != null)
                assertTrue(!(public!!.extras.get(Notification.EXTRA_TITLE)?.toString() ?: "").contains("Bob"))
            }
        }
    }

    /** Android 17 reads a channel's lock-screen value back as unset for an app's own channels, so the notification carries it too; here only the twin's existence is checked. */
    @Test
    fun theTextTwinOfAChannelExistsOnlyOnceTheOwnerAsks() {
        val spec = LockScreen.Spec("lock_test_${System.nanoTime()}", "Test", NotificationManager.IMPORTANCE_LOW)
        try {
            assertEquals(spec.id, LockScreen.channel(context, manager, spec))
            assertEquals(null, manager.getNotificationChannel(spec.id + "_text"))
            AppSettings(context).lockScreenText = true
            assertEquals(spec.id + "_text", LockScreen.channel(context, manager, spec))
            assertTrue(manager.getNotificationChannel(spec.id + "_text") != null)
        } finally {
            AppSettings(context).clear()
            manager.deleteNotificationChannel(spec.id)
            manager.deleteNotificationChannel(spec.id + "_text")
        }
    }

    @Test
    fun twoMessagesUpdateOneNotification() {
        fake.deliver("c1", "m1", "one", 1000)
        fake.deliver("c1", "m2", "two", 2000)

        eventually {
            val notification = posted().single().notification
            assertEquals("two", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertEquals(2, notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size)
        }
    }

    /** Android drops updates above 5 a second, and catching up after a reconnect is faster. */
    @Test
    fun aBurstEndsOnItsLastMessage() {
        for (i in 1..20) {
            fake.deliver("c1", "m$i", "message $i", i * 1000L)
            SystemClock.sleep(30)
        }

        eventually { assertEquals("message 20", textOf(BOB)) }
    }

    @Test
    fun aGroupIsTitledWithItsName() {
        fake.addChat("c3", "Book club", isGroup = true)
        fake.deliver("c3", "m1", "hello all", 1000)

        eventually {
            val extras = posted().single().notification.extras
            assertEquals("Book club", extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE).toString())
        }
    }

    @Test
    fun mutedRequestAndSilentEventsPostNothing() {
        fake.addChat("c3", "Muted", muted = true)
        fake.addChat("c4", "Stranger", request = true)
        fake.deliver("c3", "m1", "quiet", 1000)
        fake.deliver("c4", "m2", "do I know you?", 2000)
        fake.deliver("c1", "m3", "old news", 3000, notify = false)
        // Events are handled in order, so this one shows the others are done with.
        fake.deliver("c2", "m4", "hello", 4000)

        expect(DAN)
    }

    @Test
    fun nothingForTheThreadOnScreen_thenOneAfterLeaving() {
        thread().use {
            fake.deliver("c1", "m1", "while you look", 1000)
            shows("while you look")
            fake.deliver("c2", "m2", "meanwhile", 2000)
            expect(DAN)
        }
        // The screen closes on its own time: the notifier must have been told the thread is not on screen any more.
        eventually { assertEquals(null, Engine.onScreen); assertTrue(Engine.onScreenPerson.isEmpty()) }
        fake.deliver("c1", "m3", "after you left", 3000)
        expect(BOB, DAN)
    }

    @Test
    fun readingElsewhereRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        fake.deliver("c2", "m2", "hi", 2000)
        expect(BOB, DAN)

        fake.readElsewhere("c1")
        expect(DAN)
        assertEquals(1, summaries())

        fake.remove("c2")
        expect()
        eventually { assertEquals(0, summaries()) }
    }

    @Test
    fun openingTheThreadRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)

        thread().use { expect() }
    }

    /** What an earlier process posted is removed all the same. */
    @Test
    fun aRestartStillRemovesIt() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)

        useFake(fake)
        openEngine()
        fake.readElsewhere("c1")
        expect()
    }

    @Test
    fun theSameIdOnTwoNetworksGivesTwo() {
        val other = FakeSource().apply { addChat("c1", "Carol Example") }
        useFake(fake, other)
        openEngine()

        fake.deliver("c1", "m1", "hello", 1000)
        other.deliver("c1", "o1", "from elsewhere", 2000)

        expect(CAROL, BOB)
    }

    /** Another network with a chat of the same id as Bob's, both with a new message. */
    private fun twoNetworks(): FakeSource {
        val other = FakeSource().apply { addChat("c1", "Carol Example") }
        useFake(fake, other)
        openEngine()
        fake.deliver("c1", "m1", "hello", 1000)
        other.deliver("c1", "o1", "from elsewhere", 2000)
        expect(CAROL, BOB)
        return other
    }

    private fun shownFor(tag: String) = posted().single { addressOfTag(it.tag) == tag }.notification
    private fun textOf(tag: String) = shownFor(tag).extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    /** What the reply box of the notification does. */
    private fun reply(notification: Notification, text: String) {
        val action = notification.actions.single()
        val filled = Intent()
        val results = Bundle().apply { putCharSequence("reply", text) }
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, results)
        action.actionIntent.send(context, 0, filled)
    }

    @Test
    fun replyGoesToTheNetworkItWasPostedFor() {
        val other = twoNetworks()

        reply(shownFor(CAROL), "ok")

        expect(BOB)
        assertEquals(listOf("c1" to "ok"), other.sent)
        assertEquals(listOf("c1"), other.markedRead)
        assertTrue(fake.sent.isEmpty())
        assertTrue(fake.markedRead.isEmpty())
    }

    @Test
    fun aFailedReplySaysSoAndKeepsTheText() {
        val other = twoNetworks()
        other.sendStatus = "failed"

        reply(shownFor(CAROL), "ok")

        eventually { assertEquals("Not sent: ok", textOf(CAROL)) }
        assertTrue(other.markedRead.isEmpty())

        // The next message does not take the failure away.
        other.deliver("c1", "o2", "are you there?", System.currentTimeMillis() + 1000)
        eventually { assertEquals("are you there?", textOf(CAROL)) }
        val lines = shownFor(CAROL).extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
        assertTrue(lines.any { (it as Bundle).getCharSequence("text").toString() == "Not sent: ok" })
    }

    /** It may not have been seen yet, so the reply must not read it or take it away. */
    @Test
    fun aMessageArrivingWhileAReplyIsSentStaysUnread() {
        val other = twoNetworks()
        other.whileSending = { other.deliver("c1", "o2", "are you there?", System.currentTimeMillis() + 1000) }

        reply(shownFor(CAROL), "ok")

        fun lines() = shownFor(CAROL).extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
            .map { (it as Bundle).getCharSequence("text").toString() }
        // The reply line is added when the send answers and the new message when its event is read: which comes first
        // in the notification depends on which of the two threads is first, so the order is not what this pins.
        eventually { assertEquals(setOf("from elsewhere", "ok", "are you there?"), lines().toSet()) }
        assertEquals(3, lines().size)
        quiet()
        expect(CAROL, BOB)
        assertTrue(other.markedRead.isEmpty())
    }

    @Test
    fun aReplyWithNoAnswerFromTheNetworkMayNotHaveBeenSent() {
        val other = twoNetworks()
        other.sendStatus = "pending"

        reply(shownFor(CAROL), "ok")

        eventually { assertEquals("May not have been sent: ok", textOf(CAROL)) }
        assertTrue(other.markedRead.isEmpty())
    }

    @Test
    fun aReplyWhileStillConnectingIsNotRetried() {
        val other = twoNetworks()
        other.sendError = "still connecting"

        reply(shownFor(CAROL), "ok")

        eventually { assertEquals("Not sent (still connecting): ok", textOf(CAROL)) }
        other.sendError = null
        quiet()
        assertTrue(other.sent.isEmpty())
    }

    /** The reply box can outlive its notification. */
    @Test
    fun aFailureIsSaidEvenIfTheNotificationIsGone() {
        val other = twoNetworks()
        other.sendError = "still connecting"
        val gone = shownFor(CAROL)
        manager.cancel(notificationTag(context, android.net.Uri.parse(CAROL)), Notifier.CHAT_NOTIFICATION)
        expect(BOB)

        reply(gone, "ok")

        expect(CAROL, BOB)
        assertEquals("Not sent (still connecting): ok", textOf(CAROL))
        val title = shownFor(CAROL).extras.getCharSequence(Notification.EXTRA_TITLE)
        assertEquals("Carol Example", title.toString())
    }

    private fun linesOf(tag: String) = shownFor(tag).extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!
        .map { (it as Bundle).getCharSequence("text").toString() }

    @Test
    fun theThreadOffersTheTextOfFailedReplies() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)
        fake.sendFailure = "still connecting"
        reply(shownFor(BOB), "ok")
        eventually { assertEquals("Not sent (still connecting): ok", textOf(BOB)) }
        reply(shownFor(BOB), "again")
        eventually { assertEquals("Not sent (still connecting): again", textOf(BOB)) }
        // The next message builds the notification anew.
        fake.deliver("c1", "m2", "are you there?", System.currentTimeMillis() + 1000)
        eventually { assertEquals("are you there?", textOf(BOB)) }

        thread().use { screen ->
            eventually {
                screen.onActivity {
                    assertEquals("ok\nagain", it.findViewById<EditText>(R.id.text).text.toString())
                }
            }
        }
    }

    @Test
    fun anEditOrUnsendChangesWhatTheNotificationSays() {
        // One at a time: a page of the fake holds two.
        fake.deliver("c1", "m1", "one", 1000)
        eventually { assertEquals(listOf("one"), linesOf(BOB)) }
        fake.deliver("c1", "m2", "two", 2000)
        eventually { assertEquals(listOf("one", "two"), linesOf(BOB)) }
        fake.deliver("c1", "m3", "three", 3000)
        eventually { assertEquals(listOf("one", "two", "three"), linesOf(BOB)) }

        // "one" is past the newest page by now, which is not the same as unsent.
        fake.edit("c1", "m3", "three, corrected")
        eventually { assertEquals(listOf("one", "two", "three, corrected"), linesOf(BOB)) }
        assertTrue(shownFor(BOB).flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)

        fake.unsend("c1", "m3")
        eventually { assertEquals(listOf("one", "two"), linesOf(BOB)) }
        fake.unsend("c1", "m2")
        fake.unsend("c1", "m1")
        expect()
        eventually { assertEquals(0, summaries()) }
    }

    /** Catching up is a flood of these, and each read goes through every chat. */
    @Test
    fun silentAndStatusEventsReadNothingUnlessShown() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)
        val before = fake.chatReads

        fake.deliver("c2", "m2", "old news", 2000, notify = false)
        fake.sendStatus("c1", "m1")
        // Events are read in order, so this one shows the others are done with.
        fake.deliver("c2", "m3", "hi", 3000)

        expect(BOB, DAN)
        assertEquals(before + 1, fake.chatReads)
    }

    /** A download reports its progress many times a second; nothing about a notification changes. */
    @Test
    fun progressEventsReadNothing() {
        fake.deliver("c1", "m1", "hello", 1000)
        expect(BOB)
        val before = fake.chatReads

        repeat(50) { fake.progress("m1") }
        // Events are read in order, so this one shows the others are done with.
        fake.deliver("c2", "m3", "hi", 3000)

        expect(BOB, DAN)
        assertEquals(before + 1, fake.chatReads)
    }

    @Test
    fun aMessageWithOnlyAFileSaysWhatItCarriesNotNothing() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val notifier = Notifier(context)
            fun line(body: String, media: Media?) = notifier.lineText(Message("m", "Bob", body, "sent", 1, false, media))
            assertEquals("hello", line("hello", Media(MediaKind.PHOTO, "p.jpg", "image/jpeg", 1, "")))
            assertEquals("Photo", line("", Media(MediaKind.PHOTO, "p.jpg", "image/jpeg", 1, "")))
            assertEquals("Video", line("", Media(MediaKind.VIDEO, "c.mp4", "video/mp4", 1, "")))
            assertEquals("Voice message", line("", Media(MediaKind.VOICE, "v.ogg", "audio/ogg", 1, "")))
            assertEquals("notes.pdf", line("", Media(MediaKind.FILE, "notes.pdf", "application/pdf", 1, "")))
            assertEquals("Message", line("", null))
        }
    }

    /** A post taken back must not leave its turn behind for the next one to jump. */
    @Test
    fun postsStayApartAfterOneIsTakenBack() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val notifier = Notifier(context)
            val (a, b, c) = listOf("a", "b", "c").map { ChatKey("messenger", it) }
            notifier.replyFailed(Slot.Chat(a), "one", "Not sent")
            notifier.replySent(Slot.Chat(a), "one")
            notifier.replyFailed(Slot.Chat(b), "two", "Not sent")
            notifier.replyFailed(Slot.Chat(c), "three", "Not sent")
        }

        expect("um://chat/messenger/b", "um://chat/messenger/c")
        val (b, c) = posted().sortedBy { addressOfTag(it.tag) }.map { it.postTime }
        assertTrue("${c - b} ms apart", c - b >= 200)
    }

    private fun stops() = manager.activeNotifications.filter { it.id == Notifier.STATE_NOTIFICATION }
    private fun expectStop(text: String) = eventually {
        val extras = stops().single().notification.extras
        assertEquals(text, extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun aTemporaryStopOffersOneReconnect() {
        fake.reconnectable = true
        fake.halt("connection_lost")
        expectStop("Messenger stopped, tap to reconnect")
        assertEquals(0, fake.reconnects)

        stops().single().notification.contentIntent.send()

        eventually { assertEquals(1, fake.reconnects) }
        quiet()
        assertEquals(1, fake.reconnects)
        // Running again.
        fake.halt("")
        eventually { assertEquals(0, stops().size) }
    }

    @Test
    fun anAccountWarningOffersNoReconnect() {
        fake.halt("checkpoint_required")

        expectStop("Messenger stopped. Nothing more is sent. See Networks in Settings, or open Log for details.")
        assertTrue(stops().single().notification.contentIntent.isActivity)
        assertEquals(0, fake.reconnects)
    }

    /** Otherwise a restart into a halted engine would end notifications without a word. */
    @Test
    fun aStopFoundOnOpeningIsSaid() {
        fake.haltedCode = "checkpoint_required"
        useFake(fake)
        openEngine()

        expectStop("Messenger stopped. Nothing more is sent. See Networks in Settings, or open Log for details.")
    }

    @Test
    fun theServiceIsSticky() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun services() = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("dumpsys activity services ${context.packageName}"),
        ).use { String(it.readBytes()) }

        // The list starts the service.
        launch<ChatListActivity>().use {
            eventually { assertTrue(services(), services().contains("stopIfKilled=false")) }
        }
        context.stopService(Intent(context, EngineService::class.java))
    }

    @Test
    fun bootReceiverIsRegisteredForBoot() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val found = context.packageManager
                .queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
                .map { it.activityInfo.name }
            assertTrue(action, "dev.polymatheiia.pigeon.BootReceiver" in found)
        }
    }

    @Test
    fun chatUriRoundTripsARoomID() {
        val key = ChatKey("messenger", "!ab:cd/ef:local")
        assertEquals(key, chatKey(chatUri(key)))
        assertEquals(null, chatKey(null))
        assertEquals(null, chatKey(android.net.Uri.parse("https://chat/messenger/c1")))
    }
}
