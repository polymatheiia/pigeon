package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** An account's client can take seconds to close: that holds up its own slot and nothing else. */
class SlotCloseTest {
    private val slot = "whatsapp1"
    private val closing = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val opened = AtomicInteger()

    @Before
    fun setUp() {
        Engine.reset()
        wipeAccounts(NetworkKind.WHATSAPP)
        useFake(FakeEngineApi())
        Engine.factories[NetworkKind.WHATSAPP] = { _, name ->
            { emit ->
                val source = whatsAppSource(name, FakeEngineApi().also { it.listener = engineListener(emit); it.network = name })
                if (opened.incrementAndGet() > 1) source
                else object : Source by source {
                    override fun close() {
                        closing.countDown()
                        release.await(20, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        release.countDown()
        Engine.reset()
        wipeAccounts(NetworkKind.WHATSAPP)
    }

    @Test
    fun aSlowCloseHoldsNothingButItsOwnSlot() {
        Engine.addAccount(context, slot)
        val api = Engine.api(context)
        val removal = thread { Engine.removeAccount(context, slot) }
        assertTrue(closing.await(5, TimeUnit.SECONDS))
        val again: Thread
        try {
            assertDone(thread { Engine.inbox(api) })
            assertDone(thread { Engine.addAccount(context, "whatsapp2") })
            // The same slot waits: its files are still there, and in use.
            again = thread { Engine.addAccount(context, slot) }
            again.join(1000)
            assertTrue(again.isAlive)
            assertEquals(2, opened.get())
        } finally {
            release.countDown()
        }
        removal.join(5000)
        again.join(5000)
        assertEquals(3, opened.get())
        assertTrue(Accounts.isAdded(context, slot))
        assertEquals(setOf(slot, "whatsapp2"), Engine.others.map { it.network }.toSet())
    }

    private fun assertDone(work: Thread) {
        work.join(3000)
        assertFalse("waited for the close", work.isAlive)
    }
}
