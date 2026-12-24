package dev.polymatheiia.pigeon

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import org.json.JSONObject

/**
 * The screen of an incoming call, also over the lock screen: who is calling, and one action, Decline. It closes by
 * itself when the call ends, wherever it was answered or hung up. Nothing here answers a call.
 */
class RingActivity : ThemedActivity() {
    /** Over the phone's lock screen it can only be declined, so it does not wait for the app's own lock. */
    override val guarded get() = false

    private lateinit var network: String
    private lateinit var callID: String
    private var video = false
    private val listener: (String) -> Unit = { payload ->
        val event = runCatching { JSONObject(payload) }.getOrNull()
        if (event != null && event.optString("type") == "call" && event.optString("status") == "ended" && event.optString("messageID") == callID) finish()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        network = intent.getStringExtra(NETWORK).orEmpty()
        callID = intent.getStringExtra(CALL_ID).orEmpty()
        video = intent.getBooleanExtra(VIDEO, false)
        if (callID.isEmpty()) {
            finish()
            return
        }
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContentView(R.layout.ring)
        fitSystemBars(findViewById(android.R.id.content))
        val label = networkLabel(network)
        findViewById<TextView>(R.id.ring_name).text =
            // Kept without the text in notifications too: only a locked app must not name who is calling.
            if (AppSettings(this).appLock) getString(R.string.call_incoming_public) else intent.getStringExtra(NAME).orEmpty()
        findViewById<TextView>(R.id.ring_kind).text = getString(if (video) R.string.call_incoming_video else R.string.call_incoming_voice, label)
        findViewById<TextView>(R.id.ring_note).text = getString(R.string.call_ring_note, label)
        findViewById<Button>(R.id.ring_decline).setOnClickListener { decline() }
    }

    private fun decline() {
        findViewById<Button>(R.id.ring_decline).isEnabled = false
        declineCall(this, network, callID, video) { result ->
            result.fold({ finish() }, {
                findViewById<Button>(R.id.ring_decline).isEnabled = true
                findViewById<TextView>(R.id.ring_error).apply {
                    text = it.message ?: it.toString()
                    visibility = android.view.View.VISIBLE
                }
            })
        }
    }

    override fun onStart() {
        super.onStart()
        Engine.listen(listener)
    }

    override fun onStop() {
        Engine.unlisten(listener)
        super.onStop()
    }

    companion object {
        private const val NETWORK = "network"
        private const val CALL_ID = "call"
        private const val NAME = "name"
        private const val VIDEO = "video"

        fun intent(context: Context, network: String, callID: String, name: String, video: Boolean): Intent =
            Intent(context, RingActivity::class.java)
                .putExtra(NETWORK, network).putExtra(CALL_ID, callID).putExtra(NAME, name).putExtra(VIDEO, video)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
}
