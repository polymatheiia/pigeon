package dev.polymatheiia.pigeon

import android.app.Activity
import android.graphics.Insets
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Every screen keeps its content out of a display cutout (a notch), as it does out of the bars and the keyboard. */
class InsetsTest {
    @get:Rule val permission = notifications()

    /** The view among the content and its child that listens for insets: gets a cutout of 80 px at the top and 60 at the left. */
    private fun cutoutPadding(activity: Activity): Pair<Int, Int> {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val insets = WindowInsets.Builder().setInsets(WindowInsets.Type.displayCutout(), Insets.of(60, 80, 0, 0)).build()
        for (view in listOfNotNull<View>(content, content.getChildAt(0))) {
            view.setPadding(0, 0, 0, 0)
            view.dispatchApplyWindowInsets(insets)
            if (view.paddingTop != 0) return view.paddingLeft to view.paddingTop
        }
        return 0 to 0
    }

    private inline fun <reified T : Activity> check() {
        assumeTrue(Build.VERSION.SDK_INT >= 30)
        useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })
        ActivityScenario.launch(T::class.java).use { screen ->
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            var padding = 0 to 0
            screen.onActivity { padding = cutoutPadding(it) }
            assertEquals(T::class.java.simpleName, 60 to 80, padding)
        }
    }

    @Test fun theChatListClearsACutout() = check<ChatListActivity>()
    @Test fun theSettingsScreenClearsACutout() = check<SettingsActivity>()
    @Test fun theAccountsScreenClearsACutout() = check<AccountsActivity>()
    @Test fun theBackupScreenClearsACutout() = check<BackupActivity>()
    @Test fun theScheduledScreenClearsACutout() = check<ScheduledActivity>()
    @Test fun theTelegramLoginClearsACutout() = check<TelegramLoginActivity>()
}
