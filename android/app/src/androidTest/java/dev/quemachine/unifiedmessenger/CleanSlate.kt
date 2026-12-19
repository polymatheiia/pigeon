package dev.quemachine.unifiedmessenger

import android.util.Log
import org.junit.runner.Description
import org.junit.runner.notification.RunListener

/**
 * Starts every test from the state a fresh install has: the look settings, the chosen background picture, the font
 * size and animation scales and the high contrast text switch. A test that leaves one of them behind, or puts a
 * system setting back late, would otherwise change what the next test sees, on a screen that now reads all of them.
 * What it found dirty is logged (tag CleanSlate), so that the test that leaves it can be named.
 * Registered through the runner's `listener` argument in build.gradle.kts.
 */
class CleanSlate : RunListener() {
    override fun testStarted(description: Description) {
        val dirty = mutableListOf<String>()
        val prefs = context.getSharedPreferences(AppSettings.FILE, android.content.Context.MODE_PRIVATE)
        if (prefs.all.isNotEmpty()) dirty += "look settings ${prefs.all.keys}"
        if (BackgroundPicture.exists(context)) dirty += "background picture"
        if (AppIcons.enabled(context) != listOf(AppIcon.BLUE)) dirty += "icon ${AppIcons.enabled(context)}"
        for ((namespace, key, normal) in SYSTEM) {
            val now = runCatching { shell("settings get $namespace $key").trim() }.getOrDefault("?")
            if (now.toFloatOrNull() != normal.toFloat() && !(now == "null" && normal == "0")) dirty += "$key=$now"
        }
        if (dirty.isEmpty()) return
        Log.w(TAG, "before ${description.className.substringAfterLast('.')}.${description.methodName} found: $dirty")
        AppSettings(context).clear()
        BackgroundPicture.remove(context)
        AppIcons.apply(context, AppIcon.BLUE)
        for ((namespace, key, normal) in SYSTEM) {
            if (dirty.any { it.startsWith("$key=") }) runCatching { putSetting(namespace, key, normal) }
        }
    }

    private companion object {
        const val TAG = "CleanSlate"
        val SYSTEM = listOf(
            Triple("system", "font_scale", "1.0"),
            Triple("global", "animator_duration_scale", "1.0"),
            Triple("global", "transition_animation_scale", "1.0"),
            Triple("global", "window_animation_scale", "1.0"),
            Triple("secure", "high_text_contrast_enabled", "0"),
        )
    }
}
