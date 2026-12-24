package dev.polymatheiia.pigeon

import android.app.Activity
import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Has [action] run in place of what Back does, from [take] to [release]. Android has this only from 13, and before 16
 * it does not listen to it unless the app asks. In both cases it calls the screen's onBackPressed as it always did, so
 * a screen that uses this overrides that too, to do the same.
 */
class BackTaken(private val activity: Activity, action: () -> Unit) {
    // Not even made on an older Android, where its type does not exist.
    private val callback = if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { action() } else null

    fun take() {
        if (Build.VERSION.SDK_INT < 33 || callback == null) return
        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
    }

    fun release() {
        if (Build.VERSION.SDK_INT < 33 || callback == null) return
        activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
    }
}
