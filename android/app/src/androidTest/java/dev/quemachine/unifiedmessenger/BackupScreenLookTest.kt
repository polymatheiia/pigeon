package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import android.util.TypedValue
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The backup screen on the tokens: dp and sp, the owner's accent, 48 dp targets, a heading. */
class BackupScreenLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()
    private val folder = "content://com.example.tree/tree/Backup%3Afolder"

    @Before fun start() {
        BackupWork.reset()
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF2E7D32.toInt()
        BackupSettings(context).clear()
        useFake(fake)
        Backup.folderFactory = { _, _ -> SafFolder(MemoryDocuments()) }
    }

    @After fun stop() {
        Backup.folderFactory = Backup.defaultFolderFactory
        BackupWork.reset()
        BackupSettings(context).clear()
        Backup.keyStore(context).delete()
        Backup.unschedule(context)
        AppSettings(context).clear()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)
    private fun sp(activity: android.app.Activity, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, activity.resources.displayMetrics)

    @Test
    fun theSetupScreenMeetsTheFloorsAndItsButtonsAreOnTheAccent() {
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context, folder)).use { screen ->
            shows("Backup is off.")
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                // One filled action; the other two sit beside it, tonal (see OneActionTest).
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById<Button>(R.id.backup_setup)))
                for (id in listOf(R.id.backup_choose, R.id.backup_restore)) {
                    assertEquals(palette().accentContainer, ScreenRules.fillOf(activity.findViewById<Button>(id)))
                }
                val dp16 = (16 * activity.resources.displayMetrics.density).toInt()
                val column = activity.findViewById<android.view.View>(R.id.backup_status).parent as android.view.ViewGroup
                assertEquals(dp16, column.paddingLeft)
                assertEquals(sp(activity, 16f), activity.findViewById<TextView>(R.id.backup_status).textSize, 0.5f)
                assertTrue(activity.findViewById<EditText>(R.id.backup_pass).height >= 48 * activity.resources.displayMetrics.density - 1)
                val heading = ScreenRules.views(activity.window.decorView).filterIsInstance<TextView>().first { it.text == "Backup" }
                assertTrue(heading.isAccessibilityHeading)
                assertEquals(sp(activity, 20f), heading.textSize, 0.5f)
            }
        }
    }

    @Test
    fun theDoneScreenToo() {
        BackupSettings(context).configure(folder, System.currentTimeMillis())
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context, folder)).use { screen ->
            shows("No backup has finished yet.")
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById<Button>(R.id.backup_now)))
                // Stop is a text button: it is a way out, not the main thing to do
                assertEquals(Look.Kind.TEXT, activity.look.kindOf(activity.findViewById(R.id.backup_stop)))
            }
        }
    }
}
