package dev.quemachine.unifiedmessenger

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** The launcher icon is the one activity alias that is enabled; picking another swaps which one is. */
object AppIcons {
    private const val PACKAGE = "dev.quemachine.unifiedmessenger"

    private fun component(context: Context, icon: AppIcon) = ComponentName(context.packageName, PACKAGE + icon.alias)

    /** Enables [chosen] first, so the app never has no launcher entry, then disables the others. */
    fun apply(context: Context, chosen: AppIcon) {
        val pm = context.packageManager
        pm.setComponentEnabledSetting(component(context, chosen), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        for (icon in AppIcon.entries.filter { it != chosen }) {
            pm.setComponentEnabledSetting(component(context, icon), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        }
    }

    /** The icons that are enabled now (one, unless a change is half done). */
    fun enabled(context: Context): List<AppIcon> {
        val pm = context.packageManager
        return AppIcon.entries.filter {
            val state = pm.getComponentEnabledSetting(component(context, it))
            state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && pm.getActivityInfo(component(context, it), PackageManager.MATCH_DISABLED_COMPONENTS).enabled)
        }
    }

    /** Brings the launcher in step with the setting (a restore can change the setting without the alias). */
    fun sync(context: Context, settings: AppSettings) {
        if (enabled(context) != listOf(settings.icon)) apply(context, settings.icon)
    }
}
