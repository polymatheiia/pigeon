package dev.polymatheiia.pigeon

import android.app.Activity
import android.content.Intent
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Screens that show a code, a passphrase or the log are kept out of screenshots and the recent-apps card. */
class SecureScreensTest {
    @get:Rule val permission = notifications()

    @Before fun start() = useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun secure(intent: Intent): Boolean {
        var flag = false
        ActivityScenario.launch<Activity>(intent).use { scenario ->
            scenario.onActivity { flag = it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        }
        return flag
    }

    @Test
    fun theScreensThatShowSecretsAreSecure() {
        val screens = mapOf(
            "computer login" to LoginActivity.intent(context, "messenger"),
            "log" to Intent(context, LogActivity::class.java),
            "backup" to Intent(context, BackupActivity::class.java),
            "WhatsApp link code" to WhatsAppLoginActivity.intent(context, "whatsapp1"),
            "Telegram login" to Intent(context, TelegramLoginActivity::class.java),
        )
        for ((name, intent) in screens) assertTrue("$name is secure", secure(intent))
    }

    @Test
    fun theChatListIsNotWhenTheOwnerTurnedTheSealOff() {
        AppSettings(context).hideScreens = false
        assertEquals(false, secure(Intent(context, ChatListActivity::class.java)))
    }
}
