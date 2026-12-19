package dev.quemachine.unifiedmessenger

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginProgressTest {
    private val step = Step("display_and_wait", "", "", "", "", emptyList(), emptyList(), "code", "ABCD-1234")

    @After
    fun clean() = LoginProgress.reset()

    @Test
    fun aCodeIsKeptPerAccountUntilItsWaitEnds() {
        LoginProgress.keepPendingStep("whatsapp1", step)
        assertEquals(step, LoginProgress.pendingStep("whatsapp1"))
        assertNull(LoginProgress.pendingStep("whatsapp2"))
        assertTrue(LoginProgress.startWaiting("whatsapp1"))
        // One wait at a time for an account, and a second asks for nothing.
        assertFalse(LoginProgress.startWaiting("whatsapp1"))
        assertTrue(LoginProgress.waitingForCode("whatsapp1"))
        LoginProgress.endWaiting("whatsapp1")
        assertFalse(LoginProgress.waitingForCode("whatsapp1"))
        // The code is spent, entered or not.
        assertNull(LoginProgress.pendingStep("whatsapp1"))
    }

    @Test
    fun messengersStepIsTheNetworksStepAndResetForgetsAll() {
        LoginProgress.pendingStep = step
        assertEquals(step, LoginProgress.pendingStepFor("messenger"))
        LoginProgress.keepPendingStep("whatsapp2", step)
        LoginProgress.reset()
        assertNull(LoginProgress.pendingStep)
        assertNull(LoginProgress.pendingStep("whatsapp2"))
    }
}
