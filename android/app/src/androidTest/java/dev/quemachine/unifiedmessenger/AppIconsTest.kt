package dev.quemachine.unifiedmessenger

import android.content.Intent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class AppIconsTest {
    @Before @After
    fun reset() = AppIcons.apply(context, AppIcon.BLUE)

    private fun launcherEntries() = context.packageManager
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0)
        .map { it.activityInfo.name.substringAfterLast('.') }

    @Test
    fun exactlyOneIconIsTheLauncherEntryWhicheverIsChosen() {
        for (icon in AppIcon.entries) {
            AppIcons.apply(context, icon)
            assertEquals(listOf(icon), AppIcons.enabled(context))
            assertEquals(listOf(icon.alias.removePrefix(".")), launcherEntries())
        }
    }

    @Test
    fun syncBringsTheLauncherInStepWithTheSetting() {
        val settings = AppSettings(context)
        settings.icon = AppIcon.GREEN
        AppIcons.sync(context, settings)
        assertEquals(listOf(AppIcon.GREEN), AppIcons.enabled(context))
        settings.clear()
    }

    @Test
    fun everyIconActivityAliasOpensTheChatList() {
        for (icon in AppIcon.entries) {
            val info = context.packageManager.getActivityInfo(
                android.content.ComponentName(context.packageName, "dev.quemachine.unifiedmessenger" + icon.alias),
                android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS,
            )
            assertEquals("dev.quemachine.unifiedmessenger.ChatListActivity", info.targetActivity)
        }
    }
}
