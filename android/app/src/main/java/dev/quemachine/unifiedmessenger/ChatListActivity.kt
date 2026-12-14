package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView

class ChatListState(val chats: List<Chat>, val failures: List<String>, val loggedIn: Boolean, val noHistory: Boolean)

class ChatListActivity : Screen<ChatListState>() {
    private lateinit var chats: ChatAdapter

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content(R.layout.chat_list)
        // A login that was killed midway must not leave its cookies behind.
        if (Engine.pendingStep == null) LoginWeb.wipe(null)

        chats = ChatAdapter(this)
        findViewById<ListView>(R.id.chats).apply {
            adapter = chats
            setOnItemClickListener { _, _, position, _ ->
                val chat = chats.getItem(position)!!
                startActivity(ThreadActivity.intent(context, chat.key, chat.name))
            }
        }
        findViewById<Button>(R.id.log_in).setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        findViewById<Button>(R.id.show_log).setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        startForegroundService(Intent(this, EngineService::class.java))
    }

    override fun load(api: EngineApi, halted: String): ChatListState {
        val loggedIn = api.loggedIn()
        // While a login step runs this is refused; the next refresh will ask again.
        val noHistory = halted == "" && loggedIn && !runCatching { api.historySetUp() }.getOrDefault(true)
        val (all, failures) = Engine.inbox(api).chats()
        return ChatListState(all, failures, loggedIn, noHistory)
    }

    override fun show(data: ChatListState) {
        showError(data.failures.takeIf { it.isNotEmpty() }?.let { Exception(it.joinToString("\n")) })
        chats.clear()
        chats.addAll(data.chats)
        val unfinished = Engine.pendingStep != null
        findViewById<Button>(R.id.log_in).apply {
            text = if (unfinished) "Continue login" else "Log in"
            visibility = if (halted == "" && (!data.loggedIn || unfinished)) View.VISIBLE else View.GONE
        }
        findViewById<TextView>(R.id.notice).visibility = if (data.noHistory) View.VISIBLE else View.GONE
    }
}

private class ChatAdapter(context: Context) : ArrayAdapter<Chat>(context, android.R.layout.simple_list_item_2) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView
            ?: View.inflate(context, android.R.layout.simple_list_item_2, null)
        val chat = getItem(position)!!
        view.findViewById<TextView>(android.R.id.text1).text = chat.name.ifEmpty { "(no name)" }
        view.findViewById<TextView>(android.R.id.text2).apply {
            text = chat.preview
            maxLines = 1
        }
        return view
    }
}
