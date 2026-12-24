package dev.polymatheiia.pigeon

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.contentcapture.ContentCaptureManager

/**
 * Keeps one window from assistants and other apps: no picture and no view structure (FLAG_SECURE), no reading or
 * tapping by an accessibility service that is not an accessibility tool such as TalkBack (Android 14 and later), and no
 * content capture. A dialog is a window of its own and needs it too.
 */
internal fun Window.seal(on: Boolean) {
    if (on) addFlags(WindowManager.LayoutParams.FLAG_SECURE) else clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    context.getSystemService(ContentCaptureManager::class.java)?.isContentCaptureEnabled = !on
    // Not made yet: making it here would fix the window's features too early. The next call comes when it is there.
    val root = peekDecorView() ?: return
    if (Build.VERSION.SDK_INT >= 30) {
        root.importantForContentCapture =
            if (on) View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS else View.IMPORTANT_FOR_CONTENT_CAPTURE_AUTO
    }
    if (Build.VERSION.SDK_INT >= 34) {
        val changed = root.isAccessibilityDataSensitive != on
        root.setAccessibilityDataSensitive(if (on) View.ACCESSIBILITY_DATA_SENSITIVE_YES else View.ACCESSIBILITY_DATA_SENSITIVE_AUTO)
        // A view remembers what it took from its parent, so a change has to be told to each, from the top down.
        if (changed) inheritAgain(root)
    }
}

private fun inheritAgain(view: View) {
    if (Build.VERSION.SDK_INT < 34 || view !is ViewGroup) return
    for (i in 0 until view.childCount) view.getChildAt(i).let {
        it.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_AUTO)
        inheritAgain(it)
    }
}
