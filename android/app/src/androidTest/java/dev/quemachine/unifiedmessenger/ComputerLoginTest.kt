package dev.quemachine.unifiedmessenger

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The socket a computer sends the login to. This process stands in for adb. */
class ComputerLoginTest {
    private val results = LinkedBlockingQueue<Result<Map<String, String>>>()
    private val opened = mutableListOf<ComputerLogin>()
    private val me = { uid: Int -> uid == Process.myUid() }
    private val good = """{"c_user":"1","xs":"SECRET","datr":"SECRET"}"""

    private fun listen(allowed: (Int) -> Boolean = me, timeoutMS: Long = 120_000) =
        ComputerLogin(listOf("c_user", "xs", "datr"), allowed, timeoutMS) { results.put(it) }
            .also { opened.add(it); it.start() }

    @After
    fun closeAll() = opened.forEach { it.close() }

    private fun connect(code: String) = LocalSocket().apply {
        try {
            connect(LocalSocketAddress("um-login-$code"))
        } catch (e: IOException) {
            close()
            throw e
        }
    }

    /** What the socket answers, up to its end. A reset counts as the end. */
    private fun send(code: String, line: String): String = connect(code).use { socket ->
        socket.soTimeout = 15_000
        runCatching { socket.outputStream.write("$line\n".toByteArray()) }
        val reply = java.io.ByteArrayOutputStream()
        runCatching { socket.inputStream.copyTo(reply) }
        reply.toString()
    }

    private fun result() = results.poll(15, TimeUnit.SECONDS) ?: error("done was not called")

    @Test
    fun onlyAdbMaySend() {
        assertTrue(isAdb(2000))
        assertTrue(isAdb(0))
        assertFalse(isAdb(Process.myUid()))

        val login = listen(allowed = ::isAdb)
        assertTrue(login.code, Regex("[0-9]{6}").matches(login.code))
        assertEquals("", send(login.code, good))
        connect(login.code).close()
        assertNull(results.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test
    fun deliversOneMessage() {
        val login = listen()
        assertEquals("ok\n", send(login.code, good))
        assertEquals(mapOf("c_user" to "1", "xs" to "SECRET", "datr" to "SECRET"), result().getOrThrow())
        assertThrows(IOException::class.java) { connect(login.code) }
    }

    @Test
    fun refusesBadMessages() {
        for (line in listOf(
            "not json SECRET",
            """["SECRET"]""",
            """{"c_user":"SECRET"}""",
            """{"c_user":"1","xs":"","datr":"SECRET"}""",
            """{"c_user":"1","xs":7,"datr":"SECRET"}""",
            """{"c_user":"1","xs":"2","datr":"${"a".repeat(9000)}"}""",
        )) {
            val login = listen()
            val reply = send(login.code, line)
            assertTrue("$reply for ${line.take(40)}", reply.startsWith("error:"))
            assertFalse(reply, "SECRET" in reply)
            val failure = result().exceptionOrNull()
            assertEquals("The computer's message was not understood.", failure?.message)
            assertNull(failure?.cause)
        }
    }

    @Test
    fun aSilentSenderIsGivenUp() {
        val login = listen()
        connect(login.code).use {
            assertEquals("The computer's message was not understood.", result().exceptionOrNull()?.message)
        }
    }

    @Test
    fun givesUpAfterTheTimeout() {
        val login = listen(timeoutMS = 300)
        assertEquals("Nothing came from the computer.", result().exceptionOrNull()?.message)
        assertThrows(IOException::class.java) { connect(login.code) }
    }

    @Test
    fun closeStopsListening() {
        val login = listen(timeoutMS = 300)
        login.close()
        assertThrows(IOException::class.java) { connect(login.code) }
        assertNull(results.poll(1, TimeUnit.SECONDS))
    }
}
