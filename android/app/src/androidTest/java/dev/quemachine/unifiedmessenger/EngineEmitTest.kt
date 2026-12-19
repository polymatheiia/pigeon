package dev.quemachine.unifiedmessenger

import android.os.Handler
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** One bad payload or one failing screen must not stop the app, or the screens after it. */
class EngineEmitTest {
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }

    @Before fun start() {
        useFake(fake)
        openEngine()
    }

    @After fun stop() = Engine.reset()

    private fun onMain(block: () -> Unit) {
        val done = java.util.concurrent.CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { block(); done.countDown() }
        done.await()
    }

    @Test
    fun aPayloadThatIsNotAnEventAndAListenerThatThrowsLeaveTheOthersWorking() {
        val seen = CopyOnWriteArrayList<String>()
        val bad: (String) -> Unit = { org.json.JSONObject(it).getString("type"); error("a screen that fails") }
        val good: (String) -> Unit = { seen.add(it) }
        onMain { Engine.listen(bad); Engine.listen(good) }
        try {
            fake.listener("this is not json")
            fake.deliver("c1", "m1", "hello", 1000)
            eventually { assertEquals(1, seen.size) }
            // The engine still reads and still tells the screens, after the bad payload and the failing listener.
            fake.deliver("c1", "m2", "again", 2000)
            eventually { assertEquals(2, seen.size) }
        } finally {
            onMain { Engine.unlisten(bad); Engine.unlisten(good) }
        }
    }
}
