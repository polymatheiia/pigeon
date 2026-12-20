package dev.quemachine.unifiedmessenger

import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.Switch
import androidx.test.core.app.ActivityScenario
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * The screens that build their buttons in code each have at most one filled action; the others are tonal or text.
 * A radio or a switch is a control, not a button: it carries its state in its mark and not in a fill.
 */
class OneActionTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        isLoggedIn = false
        hasHistory = false
    }

    @Before fun start() {
        BackupWork.reset()
        AppSettings(context).clear()
        BackupSettings(context).clear()
    }

    @After fun stop() {
        BackupWork.reset()
        BackupSettings(context).clear()
        Backup.keyStore(context).delete()
        Backup.unschedule(context)
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun step(type: String, field: String = "", options: List<String> = emptyList()) =
        JSONObject()
            .put("type", type).put("id", type).put("instructions", "").put("url", "").put("userAgent", "")
            .put("waitForURLPattern", "").put("cookies", JSONArray())
            .put(
                "fields",
                if (field == "") JSONArray() else JSONArray().put(
                    JSONObject().put("id", field).put("name", field).put("type", "").put("pattern", "").put("options", JSONArray(options)),
                ),
            )
            .toString()

    private fun cookieStep() = JSONObject(step("cookies")).put("url", "http://127.0.0.1:9/").put("userAgent", "Agent/1.0")
        .put("cookies", JSONArray().put(JSONObject().put("id", "xs").put("name", "xs").put("domain", "127.0.0.1").put("required", true)))
        .toString()

    private fun buttons(activity: ThemedActivity): List<Button> =
        ScreenRules.views(activity.findViewById(android.R.id.content)).filterIsInstance<Button>()
            .filter { it !is RadioButton && it !is Switch && it.isShown }

    private fun kinds(activity: ThemedActivity) = buttons(activity).map { (it.text.toString()) to activity.look.kindOf(it) }

    private fun filled(activity: ThemedActivity) = kinds(activity).filter { it.second == Look.Kind.FILLED }.map { it.first }

    @Test
    fun theLoginChoiceHasOneFilledAction() {
        fake.loginSteps.add { cookieStep() }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            shows("In this app")
            screen.onActivity { assertEquals(kinds(it).toString(), listOf("From a computer"), filled(it)) }
        }
    }

    @Test
    fun theComputerLoginOffersOnlyACancelThatIsNotFilled() {
        fake.loginSteps.add { cookieStep() }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            eventually { androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withText("From a computer")).perform(androidx.test.espresso.action.ViewActions.click()) }
            shows("Cancel")
            screen.onActivity {
                assertEquals(kinds(it).toString(), emptyList<String>(), filled(it))
                assertEquals(Look.Kind.TONAL, it.look.kindOf(buttons(it).first { b -> b.text == "Cancel" }))
            }
        }
    }

    @Test
    fun theHistoryChoiceHasOneFilledAction() {
        fake.loginSteps.add { step("user_input", "history", listOf("restore", "skip")) }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            shows("Restore")
            screen.onActivity { assertEquals(kinds(it).toString(), listOf("Restore"), filled(it)) }
        }
    }

    @Test
    fun theBackupSetupHasOneFilledActionAndTheDoneScreenToo() {
        val folder = "content://com.example.tree/tree/Backup%3Afolder"
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context, folder)).use { screen ->
            shows("Backup is off.")
            screen.onActivity {
                assertEquals(kinds(it).toString(), listOf("Start backing up"), filled(it))
                assertEquals(Look.Kind.TONAL, it.look.kindOf(it.findViewById(R.id.backup_choose)))
                assertEquals(Look.Kind.TONAL, it.look.kindOf(it.findViewById(R.id.backup_restore)))
            }
        }
        BackupSettings(context).configure(folder, System.currentTimeMillis())
        ActivityScenario.launch<BackupActivity>(BackupActivity.intent(context, null)).use { screen ->
            screen.onActivity {
                assertEquals(kinds(it).toString(), listOf("Back up now"), filled(it))
                assertEquals(Look.Kind.TEXT, it.look.kindOf(it.findViewById(R.id.backup_stop)))
            }
        }
    }

    @Test
    fun theSettingsScreenHasOneFilledActionAndItsRadiosAndSwitchesAreControls() {
        useFake(FakeEngineApi())
        launch<SettingsActivity>().use { screen ->
            screen.onActivity { activity ->
                assertEquals(kinds(activity).toString(), listOf("Use this colour"), filled(activity))
                val controls = ScreenRules.views(activity.findViewById(android.R.id.content)).filter { it is RadioButton || it is Switch }
                assertTrue(controls.size >= 10)
                for (control in controls) {
                    control as Button
                    assertEquals("${control.text}", Look.Kind.CONTROL, activity.look.kindOf(control))
                    // Not a fill: the state is the mark's, and the words read on the screen's own ground.
                    assertTrue("${control.text} has no fill", ScreenRules.fillOf(control) == null)
                    val p = activity.look.palette
                    assertTrue("${control.text} text", PaletteGenerator.contrast(control.currentTextColor, p.surface) >= PaletteGenerator.TEXT)
                }
                // The mark of the selected one differs from the unselected one's, and reads on the ground (3 to 1).
                val radio = controls.filterIsInstance<RadioButton>().first()
                val tint = radio.buttonTintList!!
                val on = tint.getColorForState(intArrayOf(android.R.attr.state_checked, android.R.attr.state_enabled), 0)
                val off = tint.getColorForState(intArrayOf(-android.R.attr.state_checked, android.R.attr.state_enabled), 0)
                assertNotEquals(on, off)
                assertTrue(PaletteGenerator.contrast(on, activity.look.palette.surface) >= PaletteGenerator.CONTROL)
                assertTrue(PaletteGenerator.contrast(off, activity.look.palette.surface) >= PaletteGenerator.CONTROL)
            }
        }
    }

    @Test
    fun theHeaderOfTheChatListHasAtMostThreeButtonsOnTheAccentAtOnce() {
        useFake(FakeEngineApi())
        launch<ChatListActivity>().use { screen ->
            shows("New chat")
            screen.onActivity { activity ->
                val header = activity.findViewById<View>(R.id.toolbar)
                val shown = ScreenRules.views(header).filterIsInstance<Button>().filter { it.isShown }
                assertTrue("${shown.map { it.text }}", shown.size <= 3)
            }
        }
    }
}
