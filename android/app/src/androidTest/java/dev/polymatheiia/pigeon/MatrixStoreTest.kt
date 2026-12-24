package dev.polymatheiia.pigeon

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The real SDK against a few canned answers served from inside the test: that its native library loads and runs in
 * the app's process beside the others, and that what it keeps on disk cannot be read without the key.
 */
@RunWith(AndroidJUnit4::class)
class MatrixStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "matrix-store")

    private class Canned : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}"
        val asked: MutableSet<String> = java.util.Collections.synchronizedSet(sortedSetOf())

        init {
            thread(isDaemon = true) { while (!socket.isClosed) runCatching { socket.accept() }.getOrNull()?.let { thread(isDaemon = true) { serve(it) } } }
        }

        private fun serve(client: Socket) = runCatching {
            client.use {
                val input = client.getInputStream().buffered()
                fun line(): String {
                    val out = StringBuilder()
                    while (true) {
                        val c = input.read()
                        if (c < 0 || c == '\n'.code) return out.toString().trimEnd('\r')
                        out.append(c.toChar())
                    }
                }
                val (method, target) = line().split(' ')
                var length = 0
                while (true) {
                    val header = line()
                    if (header.isEmpty()) break
                    if (header.startsWith("content-length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
                }
                repeat(length) { input.read() }
                val path = target.substringBefore('?')
                asked.add("$method $path")
                // A later sync waits, as a server does, so the client does not spin.
                if (path.endsWith("/sync") && "pos=" in target) Thread.sleep(2000)
                val (status, body) = answer(method, path, "pos=" in target)
                val bytes = body.toByteArray()
                client.getOutputStream().run {
                    write("HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes)
                    flush()
                }
            }
        }

        private fun answer(method: String, path: String, again: Boolean): Pair<Int, String> = when {
            path.endsWith("/versions") -> 200 to """{"versions":["v1.11"],"unstable_features":{"org.matrix.simplified_msc3575":true}}"""
            path.endsWith("/login") && method == "GET" -> 200 to """{"flows":[{"type":"m.login.password"}]}"""
            path.endsWith("/login") -> 200 to """{"user_id":"@me:localhost","access_token":"$TOKEN","device_id":"DEVICE"}"""
            path.endsWith("/keys/upload") -> 200 to """{"one_time_key_counts":{"signed_curve25519":50}}"""
            path.endsWith("/sync") && again -> 200 to """{"pos":"2"}"""
            path.endsWith("/sync") -> 200 to """{"pos":"1","lists":{"all_rooms":{"count":1}},"rooms":{"!room:localhost":{
                "name":"$NAME","initial":true,"joined_count":2,"required_state":[
                {"type":"m.room.create","state_key":"","sender":"@other:localhost","event_id":"${'$'}c","origin_server_ts":1,"content":{"room_version":"10","creator":"@other:localhost"}},
                {"type":"m.room.member","state_key":"@me:localhost","sender":"@me:localhost","event_id":"${'$'}m","origin_server_ts":2,"content":{"membership":"join"}},
                {"type":"m.room.name","state_key":"","sender":"@other:localhost","event_id":"${'$'}n","origin_server_ts":2,"content":{"name":"$NAME"}}],
                "timeline":[{"type":"m.room.message","sender":"@other:localhost","event_id":"${'$'}t","origin_server_ts":3,"content":{"msgtype":"m.text","body":"$BODY"}}]}}}"""
            path.endsWith("/keys/query") -> 200 to """{"device_keys":{}}"""
            "auth_metadata" in path || "auth_issuer" in path || "well-known" in path || "backup" in path || "account_data" in path ->
                404 to """{"errcode":"M_NOT_FOUND","error":"none"}"""
            else -> 200 to "{}"
        }

        override fun close() = socket.close()
    }

    private fun <T : Any> wait(what: () -> String, get: () -> T?): T {
        val until = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < until) {
            get()?.let { return it }
            Thread.sleep(200)
        }
        error(what())
    }

    @Test fun theSdkRunsBesideTheOtherLibrariesAndKeepsNothingReadable() {
        dir.deleteRecursively()
        // The engine's Go library, and TDLib where the build has it, are in the process first.
        Vault.write(context, File(context.cacheDir, "matrix-store-probe" + Vault.SUFFIX)) { it.write(1) }
        TdJson.available()
        Canned().use { server ->
            val gateway = RustMatrixGateway(context, server.url, dir, ByteArray(32) { it.toByte() })
            try {
                val offers = gateway.probe()
                assertTrue(offers.password && offers.slidingSync && !offers.oauth)
                gateway.loginPassword("me", "password")
                gateway.start()
                val room = wait({ "no room; rooms ${gateway.rooms()}; asked ${server.asked}" }) { gateway.rooms().firstOrNull { it.name == NAME } }
                wait({ "no message; asked ${server.asked}" }) { gateway.items(room.id).firstOrNull { it.body == BODY } }
                assertEquals(TOKEN, gateway.saved().accessToken)
            } finally {
                gateway.close()
            }
        }
        // With the server gone a kept login cannot be gone on with: the client is not even built.
        val later = RustMatrixGateway(context, "http://127.0.0.1:1", dir, ByteArray(32) { it.toByte() })
        assertThrows(Exception::class.java) { later.restore(MatrixSaved(TOKEN, null, "@me:localhost", "DEVICE", "http://127.0.0.1:1", null)) }
        later.close()
        // SQLite takes its side files away a moment after the close: read the whole again if one went while being read.
        val kept = wait({ "the files kept changing" }) {
            runCatching { dir.walk().filter { it.isFile }.toList().map { it to it.readBytes() } }.getOrNull()
        }
        val files = kept.map { it.first }
        val found = kept.flatMap { (file, content) ->
            val bytes = content.toString(Charsets.ISO_8859_1)
            listOf(BODY, NAME, TOKEN, "@other:localhost", "!room:localhost").filter { it in bytes }.map { "$it in ${file.name}" }
        }
        android.util.Log.i("MatrixStoreTest", "files: " + files.joinToString { "${it.name} ${it.length()}" })
        assertTrue(files.any { it.name.startsWith("matrix-sdk-crypto") })
        assertEquals(emptyList<String>(), found.sorted())
        dir.deleteRecursively()
    }

    private companion object {
        const val BODY = "plaintextmarkerbody"
        const val NAME = "plaintextmarkerroom"
        const val TOKEN = "plaintextmarkertoken"
    }
}
