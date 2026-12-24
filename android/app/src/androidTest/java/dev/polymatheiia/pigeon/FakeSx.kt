package dev.polymatheiia.pigeon

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** What a real core answered (assets/simplex), by the type of the result. */
object SxFixtures {
    private val lines: List<JSONObject> by lazy {
        InstrumentationRegistry.getInstrumentation().context.assets.open("simplex/core-v7.1.10.jsonl")
            .bufferedReader().readLines().map(::JSONObject)
    }

    /** A copy of the first result of [type] that [matches], free to be changed. */
    fun result(type: String, matches: (JSONObject) -> Boolean = { true }): JSONObject {
        val found = lines.asSequence()
            .map { (it.optJSONObject("response") ?: it.getJSONObject("event")) }
            .mapNotNull { it.optJSONObject("result") }
            .first { it.getString("type") == type && matches(it) }
        return JSONObject(found.toString())
    }

    /** The answer exactly as the core sent it, for the line with this command. */
    fun raw(command: String): String =
        lines.first { it.optString("command").startsWith(command) }.getJSONObject("response").toString()

    fun contact(id: Long, name: String): JSONObject {
        val contact = result("apiChat").getJSONObject("chat").getJSONObject("chatInfo").getJSONObject("contact")
        contact.put("contactId", id).put("localDisplayName", name)
        contact.getJSONObject("profile").put("displayName", name)
        contact.remove("contactRequestId")
        return contact
    }

    fun direct(id: Long, name: String): JSONObject = JSONObject().put("type", "direct").put("contact", contact(id, name))

    fun group(id: Long, name: String, status: String = "connected"): JSONObject = JSONObject().put("type", "group").put(
        "groupInfo",
        JSONObject().put("groupId", id).put("localDisplayName", name)
            .put("groupProfile", JSONObject().put("displayName", name).put("fullName", ""))
            .put("membership", JSONObject().put("memberStatus", status)).put("chatSettings", JSONObject().put("enableNtfs", "all")),
    )

    fun item(
        id: Long,
        text: String,
        sent: Boolean = false,
        status: String = if (sent) "sndSent" else "rcvNew",
        at: String = "2026-12-24T10:20:35Z",
        member: String? = null,
    ): JSONObject {
        val direction = JSONObject().put("type", (if (member != null) "group" else "direct") + if (sent) "Snd" else "Rcv")
        if (member != null && !sent) direction.put("groupMember", JSONObject().put("localDisplayName", member))
        return JSONObject()
            .put("chatDir", direction)
            .put(
                "meta",
                JSONObject().put("itemId", id).put("itemTs", at).put("itemText", text).put("itemStatus", JSONObject().put("type", status))
                    .put("itemEdited", false).put("deletable", sent).put("editable", sent),
            )
            .put(
                "content",
                JSONObject().put("type", if (sent) "sndMsgContent" else "rcvMsgContent")
                    .put("msgContent", JSONObject().put("type", "text").put("text", text)),
            )
            .put("reactions", JSONArray())
    }

    fun newItems(info: JSONObject, vararg items: JSONObject): JSONObject = JSONObject().put("type", "newChatItems").put(
        "chatItems",
        JSONArray(items.map { JSONObject().put("chatInfo", info).put("chatItem", it) }),
    )

    fun chats(vararg chats: Pair<JSONObject, JSONObject?>, unread: Int = 0): JSONObject = JSONObject().put("type", "apiChats").put(
        "chats",
        JSONArray(
            chats.map { (info, last) ->
                JSONObject().put("chatInfo", info).put("chatItems", JSONArray(listOfNotNull(last)))
                    .put("chatStats", JSONObject().put("unreadCount", unread).put("unreadChat", false))
            },
        ),
    )

    fun page(info: JSONObject, vararg items: JSONObject): JSONObject = JSONObject().put("type", "apiChat").put(
        "chat",
        JSONObject().put("chatInfo", info).put("chatItems", JSONArray(items.toList())),
    )
}

/**
 * A core that answers from the fixtures and from what a test scripts. Commands are noted; [emit] hands an event over
 * on the caller's thread.
 */
class FakeSx(
    /** The profile there is, or none yet. */
    var user: Boolean = true,
) : SxTransport {
    val commands = CopyOnWriteArrayList<String>()
    private val scripts = CopyOnWriteArrayList<Pair<String, (String) -> JSONObject>>()
    private var listener: ((JSONObject) -> Unit)? = null
    @Volatile var closed = false

    /** Answers commands that start with [prefix]; the last script wins. */
    fun on(prefix: String, answer: (String) -> JSONObject) {
        scripts.add(0, prefix to answer)
    }

    fun fail(prefix: String, type: String) = on(prefix) { throw SxError(type) }

    fun sent(prefix: String) = commands.filter { it.startsWith(prefix) }

    fun emit(event: JSONObject) = checkNotNull(listener) { "nobody listens" }.invoke(event)

    override fun listen(onEvent: (JSONObject) -> Unit) {
        listener = onEvent
    }

    override fun send(command: String): JSONObject {
        if (closed) throw SxError("noAnswer")
        commands += command
        scripts.firstOrNull { command.startsWith(it.first) }?.let { return it.second(command) }
        return when {
            command == "/u" -> if (user) SxFixtures.result("activeUser") else throw SxError("noActiveUser")
            command.startsWith("/_create user") -> SxFixtures.result("activeUser").also { user = true }
            command.startsWith("/_start") -> SxFixtures.result("chatStarted")
            command.startsWith("/network") -> JSONObject().put("type", "networkConfig")
                .put("networkConfig", JSONObject().put("socksMode", "always").put("smpProxyMode", "unknown").put("kept", 7))
            command.startsWith("/_server_operators") -> JSONObject().put("type", "serverOperatorConditions").put(
                "conditions",
                JSONObject().put("currentConditions", JSONObject().put("conditionsId", 3))
                    .put("serverOperators", JSONArray().put(JSONObject().put("operatorId", 1).put("enabled", true))),
            )
            command.startsWith("/_get chats") -> SxFixtures.chats()
            else -> JSONObject().put("type", "cmdOk")
        }
    }

    override fun encryptFile(from: String, to: String): JSONObject {
        File(from).copyTo(File(to), overwrite = true)
        return JSONObject().put("fileKey", "key").put("fileNonce", "nonce")
    }

    override fun decryptFile(from: String, key: String, nonce: String, to: String) {
        File(from).copyTo(File(to), overwrite = true)
    }

    override fun close() {
        closed = true
    }
}
