package dev.polymatheiia.pigeon

import android.os.Debug
import android.util.Log
import dev.polymatheiia.pigeon.mobile.Mobile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.ArrayDeque

/**
 * What only an arm64 phone can answer: the SimpleX core beside the Go engine and TDLib in one process. Two throwaway
 * profiles in two databases connect over the public SimpleX servers and send 20 messages each way. Skipped where the
 * core is not (the emulator). Never run on a phone without its owner's yes.
 */
class SimplexDeviceTest {
    private class Profile(dir: File, name: String) {
        private val ctrl: Long
        private val waiting = ArrayDeque<JSONObject>()

        init {
            listOf("files", "tmp", "assets/wallpapers").forEach { File(dir, it).mkdirs() }
            val opened = LongArray(1)
            val said = SimplexNative.chatMigrateInit(bytes("${dir.path}/sx"), bytes("test-key-$name"), bytes("yesUp"), opened)
            assertTrue(String(said), JSONObject(String(said)).getString("type") == "ok")
            ctrl = opened[0]
            send("/_create user " + obj("profile" to obj("displayName" to name, "fullName" to ""), "pastTimestamp" to false))
            send("/set file paths " + obj("appFilesFolder" to "${dir.path}/files", "appTempFolder" to "${dir.path}/tmp", "appAssetsFolder" to "${dir.path}/assets"))
            send("/_start main=on")
        }

        fun send(command: String): JSONObject {
            val answer = JSONObject(String(SimplexNative.chatSendCmd(ctrl, bytes(command))))
            return answer.optJSONObject("result") ?: throw AssertionError(answer.getJSONObject("error").toString())
        }

        /** The next event of this type, within a minute. Others are kept. */
        fun await(type: String, matches: (JSONObject) -> Boolean = { true }): JSONObject {
            val end = System.currentTimeMillis() + 60_000
            waiting.firstOrNull { it.getString("type") == type && matches(it) }?.let { waiting.remove(it); return it }
            while (System.currentTimeMillis() < end) {
                val said = String(SimplexNative.chatRecvMsgWait(ctrl, 500_000))
                if (said.isEmpty()) continue
                val event = JSONObject(said).optJSONObject("result") ?: continue
                if (event.getString("type") == type && matches(event)) return event
                waiting.add(event)
            }
            throw AssertionError("no $type within a minute")
        }

        fun close() {
            send("/_stop")
            SimplexNative.chatCloseStore(ctrl)
        }
    }

    @Test
    fun theCoreRunsBesideTheOtherNetworks() {
        assumeTrue("no SimpleX core here", SimplexNative.present)
        // The other two native libraries first: their runtimes are what the core has to live with.
        Mobile.touch()
        if (Telegram.configured) System.loadLibrary("tdjsonjava")
        assertTrue(SimplexNative.load())
        memory("loaded")
        val root = File(context.cacheDir, "sxspike").apply { deleteRecursively() }
        val a = Profile(File(root, "a"), "spikea")
        val b = Profile(File(root, "b"), "spikeb")
        try {
            val link = a.send("/_connect 1").getJSONObject("connLinkInvitation").getString("connFullLink")
            b.send("/_connect 1 $link")
            val toB = "@" + a.await("contactConnected").getJSONObject("contact").getLong("contactId")
            val toA = "@" + b.await("contactConnected").getJSONObject("contact").getLong("contactId")
            memory("connected")
            repeat(20) { n ->
                for ((from, chat, to) in listOf(Triple(a, toB, b), Triple(b, toA, a))) {
                    val text = "message $n from $chat \uD83D\uDC26"
                    val body = JSONArray().put(obj("msgContent" to obj("type" to "text", "text" to text), "mentions" to JSONObject()))
                    from.send("/_send $chat json $body")
                    to.await("newChatItems") { it.toString().contains("message $n from") }
                    Runtime.getRuntime().gc()
                }
            }
            memory("sent")
        } finally {
            a.close()
            b.close()
            root.deleteRecursively()
        }
    }

    private fun memory(at: String) = Log.i("SimplexDeviceTest", "$at: ${Debug.getPss() / 1024} MB")

    private companion object {
        fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)
        fun obj(vararg fields: Pair<String, Any>) = JSONObject().apply { fields.forEach { put(it.first, it.second) } }
    }
}
