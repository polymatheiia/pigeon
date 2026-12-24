package dev.polymatheiia.pigeon

import android.util.Log
import org.junit.runner.Description
import org.junit.runner.notification.RunListener

/**
 * Starts every test from the state a fresh install has, but with no movement between windows and no notifications popping up: the look settings,
 * the chosen background picture, the font size and animation scales and the high contrast text switch. A test that leaves one of them behind, or puts a
 * system setting back late, would otherwise change what the next test sees, on a screen that now reads all of them.
 * Chat notifications and the kept words of failed replies go too.
 * What it found dirty is logged (tag CleanSlate), so that the test that leaves it can be named.
 * Registered through the runner's `listener` argument in build.gradle.kts.
 */
class CleanSlate : RunListener() {
    override fun testRunStarted(description: Description) {
        TestHooks.capture()
    }

    override fun testStarted(description: Description) {
        val dirty = mutableListOf<String>()
        TestHooks.resetAll().let { if (it.isNotEmpty()) dirty += "hooks $it" }
        // A build with the api keys would open the real Telegram beside a test's fake one.
        Engine.builtIn = { emptyList() }
        // The system starts a daily backup at once while charging, and it would run into the next test's engine.
        Backup.place = { _, _ -> }
        // The first-run lines are not what a test is about; the test of one clears it first.
        Hints(context).markSeen(Hints.LONG_PRESS)
        // New chat starts on the network used last, which must not be the last test's.
        context.getSharedPreferences("new-chat", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        // A notification of the last test pops up over the header, and a tap meant for a button there opens its chat.
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }.forEach {
            dirty += "notification ${it.tag}"
            manager.cancel(it.tag, it.id)
        }
        // Left without chats for three seconds, Android takes the summary away itself and drops the next ones too.
        manager.cancel(Notifier.SUMMARY)
        // The words of a reply that failed would turn up in another test's thread of the same chat.
        context.getSharedPreferences("unsent-replies", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = context.getSharedPreferences(AppSettings.FILE, android.content.Context.MODE_PRIVATE)
        if (prefs.all.isNotEmpty()) dirty += "look settings ${prefs.all.keys}"
        if (BackgroundPicture.exists(context)) dirty += "background picture"
        dirty += dirtySystem().map { (key, now) -> "$key=$now" }
        if (dirty.isEmpty()) return
        Log.w(TAG, "before ${description.className.substringAfterLast('.')}.${description.methodName} found: $dirty")
        AppSettings(context).clear()
        BackgroundPicture.remove(context)
        for ((namespace, key, normal) in SYSTEM) {
            if (dirty.any { it.startsWith("$key=") }) runCatching { putSetting(namespace, key, normal) }
        }
    }

    companion object {
        private const val TAG = "CleanSlate"

        /**
         * The system settings that are not as a fresh install has them, as key to value now. Read in-process: a setting
         * that was never written reads as its default, and no shell is started per test.
         */
        fun dirtySystem(): List<Pair<String, String>> {
            val resolver = context.contentResolver
            return SYSTEM.mapNotNull { (namespace, key, normal) ->
                val unset = if (key.endsWith("_scale") || key == "heads_up_notifications_enabled") 1f else 0f
                val now = when (namespace) {
                    "system" -> android.provider.Settings.System.getFloat(resolver, key, unset)
                    "global" -> android.provider.Settings.Global.getFloat(resolver, key, unset)
                    else -> android.provider.Settings.Secure.getFloat(resolver, key, unset)
                }
                if (now != normal.toFloat()) key to now.toString() else null
            }
        }

        private val SYSTEM = listOf(
            Triple("system", "font_scale", "1.0"),
            Triple("global", "animator_duration_scale", "1.0"),
            // Off, unlike on a new phone: a tap sent while a screen still slides in lands beside a small button.
            Triple("global", "transition_animation_scale", "0"),
            Triple("global", "window_animation_scale", "0"),
            // A pop-up of an earlier test stays up for seconds after its notification is gone, and takes the tap meant for the screen.
            Triple("global", "heads_up_notifications_enabled", "0"),
            Triple("secure", "high_text_contrast_enabled", "0"),
        )
    }
}
