package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/** Small fixes of the final review (items 38, 40, 42, 43), each with its test. */
class SmallFixesTest {
    @Test
    fun theStandingNotificationOpensTheApp() {
        val notification = EngineService.notification(context, "engine")
        assertTrue(notification.contentIntent.isActivity)
        assertTrue(notification.contentIntent.isImmutable)
    }

    @Test
    fun anUnknownNetworkIsNamedInTheError() {
        val inbox = Inbox(emptyList())
        try {
            inbox.source("whatsapp7")
            fail("a network that is not there")
        } catch (e: NoSuchElementException) {
            assertTrue(e.message, e.message!!.contains("whatsapp7"))
        }
    }

    @Test
    fun theTailOfALogStartsAtACharacterNotInTheMiddleOfOne() {
        val file = File.createTempFile("log", null, context.cacheDir)
        try {
            // Each letter is two bytes: a cut at an odd offset lands inside one.
            file.writeText("\u00e9".repeat(50) + "end", Charsets.UTF_8)
            for (max in 40L..45L) {
                val text = LogTail.read(file, max)
                assertTrue("[$text] has a broken character", !text.contains('\uFFFD'))
                assertTrue(text.endsWith("end"))
            }
            assertEquals(file.readText(), LogTail.read(file, 10_000))
        } finally {
            file.delete()
        }
    }

    @Test
    fun aWhatsAppLabelAsksForTheNumberUntilItHasOneAndThenKeepsIt() {
        val api = FakeEngineApi()
        // With two accounts, so that the label tells them apart.
        wipeAccounts(NetworkKind.WHATSAPP)
        Accounts.mark(context, "whatsapp1")
        Accounts.mark(context, "whatsapp2")
        val source = whatsAppSource("whatsapp1", api)
        assertEquals("WhatsApp 1", source.label)
        assertEquals("WhatsApp 1", source.label)
        assertEquals(2, api.accountNameCalls)
        api.accountName = "+48123456789"
        assertEquals("WhatsApp 1 +48123456789", source.label)
        repeat(5) { source.label }
        assertEquals(3, api.accountNameCalls)
        wipeAccounts(NetworkKind.WHATSAPP)
    }

    @Test
    fun aNetworkWithoutAnEngineIsRefusedByNameNotByACastFailure() {
        val inbox = Inbox(listOf(FakeSource("plain")))
        try {
            Engine.engineOf(inbox, "plain")
            fail("no engine")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("plain"))
        }
        val with = Inbox(listOf(whatsAppSource("whatsapp1", FakeEngineApi())))
        assertTrue(with.source("whatsapp1").engine != null)
        assertEquals(listOf("whatsapp1"), with.whatsAppSources().map { it.network })
    }

    @Test
    fun theEngineIsNeverOpenedOnTheMainThread() {
        useFake(FakeEngineApi())
        var failure: Throwable? = null
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            failure = runCatching { Engine.api(context) }.exceptionOrNull()
        }
        assertTrue(failure.toString(), failure is IllegalStateException)
        // And it is not remembered as the engine's own failure: the next call, off the main thread, opens it.
        openEngine()
        Engine.reset()
    }

    @Test
    fun theSmallestTextThatCarriesMeaningIsThirteenSp() {
        val size = context.resources.getDimension(R.dimen.text_caption)
        assertTrue("$size", size >= Ui.sp(context, 13f) - 0.01f)
    }
}
