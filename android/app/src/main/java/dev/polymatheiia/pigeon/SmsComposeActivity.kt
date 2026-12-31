package dev.polymatheiia.pigeon

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/**
 * Opened for an `sms:` link. Any app or web page can send one, so it only opens the thread with the words typed in:
 * sending is the owner's tap.
 */
class SmsComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Split while still encoded, then decoded once: a "&" or "%" in the words is theirs.
        val link = intent.data?.encodedSchemeSpecificPart.orEmpty()
        val address = Uri.decode(link.substringBefore('?'))
        val body = intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: link.substringAfter('?', "").split('&').firstOrNull { it.startsWith("body=") }?.let { Uri.decode(it.removePrefix("body=")) }
        if (address.isEmpty()) {
            startActivity(Intent(this, NewChatActivity::class.java))
            return finish()
        }
        if (!SmsStore.isNumber(address)) return refuse(getString(R.string.sms_no_reply))
        val app = applicationContext
        Engine.call(app, { api ->
            Engine.refreshSms(app)
            Engine.inbox(api).source(NetworkKind.SMS.id).startChat(address)
        }) { result ->
            if (isDestroyed) return@call
            result.fold({
                val key = ChatKey(NetworkKind.SMS.id, it)
                if (!body.isNullOrEmpty()) Drafts.offer(Slot.Chat(key), Drafts.Draft(body, null, null, null))
                startActivity(ThreadActivity.intent(this, key, address))
                finish()
            }, { refuse(getString(R.string.sms_not_default)) })
        }
    }

    private fun refuse(why: String) {
        Toast.makeText(this, why, Toast.LENGTH_LONG).show()
        finish()
    }
}
