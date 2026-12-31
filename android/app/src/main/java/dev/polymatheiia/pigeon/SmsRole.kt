package dev.polymatheiia.pigeon

import android.app.role.RoleManager
import android.content.Context

/** Whether Pigeon is, or may be asked to be, the phone's SMS app. */
object SmsRole {
    /** For tests: the real role cannot be taken away without the app under test being killed. */
    var heldForTest: Boolean? = null

    fun offered(context: Context): Boolean = BuildConfig.SMS_ROLE

    fun held(context: Context): Boolean =
        heldForTest ?: (offered(context) && context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS))
}
