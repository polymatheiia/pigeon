package dev.polymatheiia.pigeon

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The real SDK against the throwaway server of scripts/matrix-test-server.sh. Skipped, and said so in the run's
 * output, when the server cannot be reached: an emulator needs `adb reverse tcp:8008 tcp:8008` first, and the text
 * output of `am instrument` counts a skipped test among the "OK" ones. It shows
 * that two accounts talk encrypted, that a second device is verified by emoji, and what the stores hold in the clear.
 */
@RunWith(AndroidJUnit4::class)
class MatrixServerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = File(context.cacheDir, "matrix-server")

    private companion object {
        const val SKIPPED = "SKIPPED MatrixServerTest: the throwaway server is not reachable (adb reverse tcp:8008 tcp:8008)"
    }

    private class Device(val gateway: MatrixGateway, val dir: File, val key: ByteArray) : MatrixListener {
        val steps = LinkedBlockingQueue<MatrixVerification>()
        override fun verification(step: MatrixVerification) { steps.add(step) }
        inline fun <reified T : MatrixVerification> next(): T {
            while (true) {
                val step = checkNotNull(steps.poll(30, TimeUnit.SECONDS)) { "no ${T::class.simpleName}" }
                if (step is T) return step
                check(step !is MatrixVerification.Cancelled) { "cancelled" }
            }
        }
    }

    /** The way to the server, which a test can cut: what a phone without a network sees. */
    private class Link(to: String) : java.io.Closeable {
        private val address = URL(to).let { InetSocketAddress(it.host, it.port) }
        private val accepting = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        private val open = java.util.concurrent.ConcurrentLinkedQueue<Socket>()
        @Volatile var cut = false
            set(value) {
                field = value
                if (value) while (true) (open.poll() ?: break).close()
            }
        val url = "http://127.0.0.1:${accepting.localPort}"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val near = runCatching { accepting.accept() }.getOrNull() ?: break
                    if (cut) {
                        near.close()
                        continue
                    }
                    val far = Socket().apply { connect(address, 3000) }
                    open.add(near)
                    open.add(far)
                    pipe(near, far)
                    pipe(far, near)
                }
            }
        }

        private fun pipe(from: Socket, to: Socket) = thread(isDaemon = true) {
            runCatching { from.getInputStream().copyTo(to.getOutputStream(), 4096) }
            runCatching { from.close() }
            runCatching { to.close() }
        }

        override fun close() {
            accepting.close()
            cut = true
        }
    }

    private fun skipWithoutServer() {
        if (server.isEmpty()) {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "\n$SKIPPED\n") })
        }
        assumeTrue(SKIPPED, server.isNotEmpty())
    }

    private fun device(name: String, user: String, at: String = server): Device {
        val dir = File(base, name)
        val key = ByteArray(32) { (name.hashCode() + it).toByte() }
        val gateway = RustMatrixGateway(context, at, dir, key.clone())
        val device = Device(gateway, dir, key)
        gateway.listener = device
        assertTrue(gateway.probe().slidingSync)
        gateway.loginPassword(user, "throwaway-password")
        gateway.start()
        return device
    }

    private fun <T : Any> wait(what: String, get: () -> T?): T {
        val until = System.currentTimeMillis() + 40_000
        while (System.currentTimeMillis() < until) {
            get()?.let { return it }
            Thread.sleep(200)
        }
        error("waited for $what")
    }

    @Test fun twoUsersTalkEncryptedAndTheStoresHoldNothingPlain() {
        skipWithoutServer()
        base.deleteRecursively()
        val run = System.currentTimeMillis()
        val roomName = "roomname$run"
        val body = "plaintextmarker$run"
        val fileBody = "filemarker$run"
        val alice = device("alice", "alice")
        val bob = device("bob", "bob")
        var second: Device? = null
        try {
            val room = alice.gateway.group(roomName, listOf("@bob:localhost"))
            wait("the invite") { bob.gateway.rooms().firstOrNull { it.id == room && it.invite } }
            bob.gateway.accept(room)
            wait("bob joining") { bob.gateway.rooms().firstOrNull { it.id == room && !it.invite } }
            wait("the room as encrypted") { alice.gateway.rooms().firstOrNull { it.id == room && it.encrypted } }
            bob.gateway.items(room)
            alice.gateway.items(room)

            val content = JSONObject().put("msgtype", "m.text").put("body", body).toString()
            val event = alice.gateway.send(room, "m.room.message", content)
            val seen = wait("bob reading it") { bob.gateway.items(room).firstOrNull { it.eventID == event && it.kind == MatrixKind.TEXT } }
            assertEquals(body, seen.body)
            // A device its owner signed needs no mark, though bob has verified nobody.
            assertTrue(!seen.unverified)
            // The server itself holds it only encrypted.
            assertEquals("m.room.encrypted", stored(alice.gateway.saved().accessToken, room, event).getString("type"))

            bob.gateway.toggleReaction(room, event, "x")
            wait("the reaction") { alice.gateway.items(room).firstOrNull { it.eventID == event && it.reactions.isNotEmpty() } }

            val file = File(base, "note.txt").apply { writeText(fileBody) }
            val fileID = alice.gateway.sendFile(room, MatrixUpload(file.path, MediaKind.FILE, "text/plain", 0, 0, 0))
            val got = wait("the file") { bob.gateway.items(room).firstOrNull { it.eventID == fileID && it.file != null } }
            val into = File(base, "downloaded")
            bob.gateway.download(got.file!!.source, "text/plain", into)
            assertEquals(fileBody, into.readText())

            // A second device of alice, verified by emoji with the first.
            val more = device("alice2", "alice").also { second = it }
            wait("another device to verify with") { more.gateway.trust().takeIf { it.otherDevices } }
            // Not verified yet: it can send nothing to an encrypted room.
            wait("the new device seeing the room") { more.gateway.rooms().firstOrNull { it.id == room && it.encrypted } }
            val early = runCatching { more.gateway.send(room, "m.room.message", content) }
            assertTrue("sent from an unverified login", early.isFailure)
            assertTrue("${early.exceptionOrNull()?.message}", "not verified" in early.exceptionOrNull()?.message.orEmpty())
            more.gateway.requestVerification()
            alice.next<MatrixVerification.Requested>()
            alice.gateway.acceptVerification()
            more.next<MatrixVerification.Accepted>()
            more.gateway.startEmoji()
            val theirs = alice.next<MatrixVerification.Emojis>()
            val ours = more.next<MatrixVerification.Emojis>()
            assertEquals(theirs, ours)
            assertEquals(7, ours.emojis.size)
            alice.gateway.confirmEmoji()
            more.gateway.confirmEmoji()
            alice.next<MatrixVerification.Done>()
            more.next<MatrixVerification.Done>()
            wait("the second device as verified") { more.gateway.trust().takeIf { it.verified } }
            wait("the verified device sending") { runCatching { more.gateway.send(room, "m.room.message", content) }.getOrNull() }

            val recovery = alice.gateway.enableRecovery()
            assertTrue(recovery.length > 20)
            assertTrue("the keys are in the backup", alice.gateway.uploadKeys(30_000))

            // The login goes on from what was saved.
            val saved = bob.gateway.saved()
            bob.gateway.close()
            val again = RustMatrixGateway(context, server, bob.dir, bob.key.clone())
            again.restore(saved)
            again.start()
            try {
                // One message is read without opening the room.
                wait("the message by itself") { again.peek(room, event)?.takeIf { it.body == body } }
                wait("the history after a restart") { again.items(room).firstOrNull { it.body == body } }
            } finally {
                again.close()
            }
            // A soft logout: the same device signs in again on its stores, and nobody else can.
            val other = RustMatrixGateway(context, server, bob.dir, bob.key.clone())
            other.signInAs(saved)
            val mixed = runCatching { other.loginPassword("alice", "throwaway-password") }.exceptionOrNull()
            assertTrue("${mixed?.message}", "match the account" in mixed?.message.orEmpty())
            other.close()
            val back = RustMatrixGateway(context, server, bob.dir, bob.key.clone())
            try {
                back.signInAs(saved)
                back.loginPassword("bob", "throwaway-password")
                assertEquals(saved.deviceID, back.saved().deviceID)
                back.start()
                wait("the history after signing in again") { back.items(room).firstOrNull { it.body == body } }
            } finally {
                back.close()
            }
            // The same name again, right after a start, with the room not loaded yet: the new file, not the old one.
            val kept = alice.gateway.saved()
            alice.gateway.close()
            val restarted = RustMatrixGateway(context, server, alice.dir, alice.key.clone())
            try {
                restarted.restore(kept)
                restarted.start()
                wait("the room after a restart") { restarted.rooms().firstOrNull { it.id == room } }
                val secondID = restarted.sendFile(room, MatrixUpload(file.path, MediaKind.FILE, "text/plain", 0, 0, 0))
                assertTrue("the earlier file was taken for this one", secondID != fileID)
                assertTrue("not an event: $secondID", secondID.startsWith("$"))
                wait("the second file") { restarted.items(room).firstOrNull { it.eventID == secondID && it.file != null } }
            } finally {
                restarted.close()
            }
            more.gateway.close()

            // What the SDK wrote, searched for what must not be readable in it.
            val secrets = mapOf(
                "message" to body, "file" to fileBody, "room name" to roomName, "recovery key" to recovery,
                "bob's token" to saved.accessToken,
            )
            val found = sortedSetOf<String>()
            var files = 0
            for (file in base.walk().filter { it.isFile && it.name != "note.txt" && it.name != "downloaded" }) {
                files++
                val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
                for ((what, text) in secrets) if (text in bytes) found.add("$what in ${file.relativeTo(base)}")
            }
            assertTrue(files > 3)
            assertEquals(emptyList<String>(), found.toList())
        } finally {
            listOf(alice, bob, second).forEach { runCatching { it?.gateway?.close() } }
            base.deleteRecursively()
        }
    }

    @Test fun aFileSentWithoutANetworkIsPendingAndGoesOnceWhenItReturns() {
        skipWithoutServer()
        base.deleteRecursively()
        Link(server).use { link ->
            val carol = device("carol", "carol", link.url)
            val dave = device("dave", "dave")
            try {
                wait("the first device as verified by itself") { carol.gateway.trust().takeIf { it.verified } }
                val room = carol.gateway.group("offline", listOf("@dave:localhost"))
                wait("the invite") { dave.gateway.rooms().firstOrNull { it.id == room && it.invite } }
                dave.gateway.accept(room)
                wait("the room as joined and encrypted") { carol.gateway.rooms().firstOrNull { it.id == room && it.encrypted } }
                // One message first, so that the keys are shared while there is a network.
                val first = carol.gateway.send(room, "m.room.message", JSONObject().put("msgtype", "m.text").put("body", "one").toString())
                wait("dave reading it") { dave.gateway.items(room).firstOrNull { it.eventID == first && it.kind == MatrixKind.TEXT } }
                carol.gateway.items(room)

                link.cut = true
                val file = File(base, "late.txt").apply { writeText("late") }
                val id = carol.gateway.sendFile(room, MatrixUpload(file.path, MediaKind.FILE, "text/plain", 0, 0, 0))
                assertEquals("pending", carol.gateway.items(room).first { it.eventID == id }.status)
                // One the owner takes back while it waits never goes.
                val regretted = File(base, "regretted.txt").apply { writeText("no") }
                val other = carol.gateway.sendFile(room, MatrixUpload(regretted.path, MediaKind.FILE, "text/plain", 0, 0, 0))
                assertTrue("the first file was taken for this one", other != id)
                assertTrue(carol.gateway.abandon(room, other))
                wait("it gone from the thread") { Unit.takeIf { carol.gateway.items(room).none { it.eventID == other } } }
                Thread.sleep(5000)
                link.cut = false
                wait("the file, with nothing done by hand") { dave.gateway.items(room).firstOrNull { it.file?.name == "late.txt" } }
                Thread.sleep(3000)
                assertEquals(1, dave.gateway.items(room).count { it.file?.name == "late.txt" })
                assertEquals(0, dave.gateway.items(room).count { it.file?.name == "regretted.txt" })
            } finally {
                carol.gateway.close()
                dave.gateway.close()
                base.deleteRecursively()
            }
        }
    }

    private fun stored(token: String, room: String, event: String): JSONObject {
        val url = URL("$server/_matrix/client/v3/rooms/${java.net.URLEncoder.encode(room, "UTF-8")}/event/${java.net.URLEncoder.encode(event, "UTF-8")}")
        val connection = url.openConnection() as HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $token")
        return JSONObject(connection.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
    }

    /**
     * Where the server is from here, "" if nowhere: the emulator's name for this computer, or its own loopback after
     * `adb reverse tcp:8008 tcp:8008`, for an emulator that cannot open connections to the computer.
     */
    private val server: String by lazy {
        listOf("10.0.2.2", "127.0.0.1").firstOrNull { host ->
            runCatching { Socket().use { it.connect(InetSocketAddress(host, 8008), 3000) } }.isSuccess
        }?.let { "http://$it:8008" }.orEmpty()
    }
}
