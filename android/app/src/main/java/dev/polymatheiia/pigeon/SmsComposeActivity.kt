package dev.polymatheiia.pigeon

import android.app.Activity
import android.os.Bundle

/** Opened for an `sms:` link. */
class SmsComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish()
    }
}
