package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.Mobile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stop or a failure is said in words, with the next step, and the engine's own word only as a detail. */
class HaltsTest {
    @Test
    fun everyCodeTheEngineCanSendHasASentenceWithAStep() {
        for (code in listOf("checkpoint", "challenge", "consent", "suspended", "logged-out", "rate-limited", "send-rejected", "something-new")) {
            val text = Halts.banner(code, "Messenger").toString()
            val sentence = text.substringBefore('\n')
            assertTrue(text, sentence.startsWith("Messenger "))
            assertTrue(text, sentence.contains("Nothing more is sent"))
            assertFalse("the code is a detail, not the sentence: $sentence", sentence.contains("Details") || sentence.contains("$code."))
            // A code the sentence already explains is not repeated; only an unknown one is shown, for whoever looks it up.
            if (code == "something-new") assertTrue(text, text.endsWith("\nDetails: $code"))
            else assertEquals(sentence, text)
        }
        for (code in listOf("wa-logged-out", "wa-main-device-gone", "wa-unknown-logout", "wa-not-logged-in")) {
            assertTrue(code, Halts.banner(code, "WhatsApp 1").toString().contains("Link it again"))
        }
        for (code in listOf("wa-temporary-ban", "wa-client-outdated")) {
            val text = Halts.banner(code, "WhatsApp 1").toString()
            assertTrue(text, text.startsWith("WhatsApp 1 ") && "Nothing more is sent" in text && "Details" !in text)
        }
        assertTrue(Halts.headline("checkpoint", "Instagram").contains("log in again"))
        // Only a stop that Reconnect ends may name it, and these are not: the way on is to start again after a look at the account.
        for (code in listOf("suspended", "rate-limited", "send-rejected", "wa-temporary-ban", "wa-client-outdated")) {
            val text = Halts.headline(code, "Instagram")
            assertTrue(text, "start again in Settings" in text)
            assertFalse(text, "Reconnect" in text)
        }
        assertFalse(Halts.headline("something-new", "Instagram").contains("Reconnect"))
        assertTrue(Halts.headline("Telegram ended the session", "Telegram").startsWith("Telegram ended"))
    }

    @Test
    fun everyStopHasOneWayOut() {
        fun out(code: String, reconnectable: Boolean = false, network: String = "messenger") = WayOut.of(SourceState(code, reconnectable), network)
        assertEquals(WayOut.NONE, out(""))
        assertEquals(WayOut.RECONNECT, out("offline", reconnectable = true))
        for (code in listOf("logged-out", "checkpoint", "challenge", "consent", "wa-logged-out")) assertEquals(code, WayOut.LOG_IN, out(code))
        for (code in listOf("suspended", "rate-limited", "send-rejected", "wa-temporary-ban", "wa-client-outdated", "wa-stream-replaced", "something-new")) {
            assertEquals(code, WayOut.START_AGAIN, out(code))
        }
        // Telegram's stops end with a login, never from the engine.
        assertEquals(WayOut.LOG_IN, out("Telegram ended the session", network = "telegram"))
        assertEquals(WayOut.LOG_IN, out("something-new", network = "telegram"))
    }

    @Test
    fun startingAgainSaysThatTheOwnerCheckedTheAccount() {
        val fake = FakeEngineApi().apply { haltedCode = "suspended" }
        val source = EngineSource.messenger(fake)
        source.startAgain()
        assertEquals(listOf(CHECKED_ACCOUNT), fake.resumeConfirmations.toList())
        assertEquals("", source.state().stopped)
    }

    @Test
    fun anErrorIsASentenceAndTheOriginalIsADetail() {
        assertEquals(
            "This network stopped after an account warning. Check the account, then log in again.\nDetails: stopped after an account warning",
            Halts.error(IllegalStateException("stopped after an account warning")).toString(),
        )
        val chain = Halts.error(RuntimeException("core: send: rpc error: code = Unavailable desc = EOF")).toString()
        assertTrue(chain, chain.startsWith("Something went wrong. Try again, or open Log for details.\n"))
        assertTrue(chain, chain.endsWith("EOF"))
        assertTrue(Halts.error(java.net.UnknownHostException("x")).toString().startsWith("No connection."))
        // The app's own sentence is not wrapped.
        assertEquals("The group may already have created.", Halts.error(IllegalStateException("The group may already have created.")).toString())
        // A class name is not shown as the whole error.
        assertTrue(Halts.error(java.io.FileNotFoundException()).toString().startsWith("Something went wrong."))
    }

    @Test
    fun theEnginesSendRateLimitIsAShortNoticeToWait() {
        val text = Halts.error(IllegalStateException("${Mobile.ErrCodeSendRate}: sending too fast: wait a moment")).toString()
        assertEquals("Sending too fast. Wait a moment, then send again.", text)
        // The code inside a wrapped chain is still found, and the words around it do not matter.
        assertEquals(text, Halts.error(RuntimeException("core: send: ${Mobile.ErrCodeSendRate}: wait a moment")).toString())
        // The words alone are not the engine's code: they are an unknown error.
        assertTrue(Halts.error(IllegalStateException("sending too fast: wait a moment")).toString().startsWith("sending too fast"))
        assertEquals(EngineFault.SEND_RATE, EngineFault.of(IllegalStateException("x ${Mobile.ErrCodeSendRate}")))
        assertEquals(null, EngineFault.of(IllegalStateException("sending too fast")))
    }

    @Test
    fun theEnginesSearchAndLookupLimitsAreShownAsTheyAreWithTheirTime() {
        assertEquals(
            "too many searches: try again later after 14:30",
            Halts.error(RuntimeException("core: search: too many searches: try again later after 14:30")).toString(),
        )
        assertEquals(
            "too many number lookups: try again later after 09:05",
            Halts.error(IllegalStateException("too many number lookups: try again later after 09:05")).toString(),
        )
    }
}
