package dev.polymatheiia.pigeon

import android.content.res.Configuration
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The login screens and the step form on the tokens: dp and sp, the owner's accent, a code that wraps. */
class LoginLooksTest {
    @get:Rule val permission = notifications()

    @Before fun start() {
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF6D3FBF.toInt()
        wipeAccounts(NetworkKind.WHATSAPP)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
        wipeAccounts(NetworkKind.WHATSAPP)
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)
    private fun sp(view: View, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, view.resources.displayMetrics)
    private fun dp(view: View, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, view.resources.displayMetrics)

    private fun waStep(type: String, display: String = "", data: String = "") = JSONObject()
        .put("type", type).put("id", type).put("instructions", "").put("url", "").put("userAgent", "")
        .put("waitForURLPattern", "").put("cookies", JSONArray())
        .put("fields", if (type != "user_input") JSONArray() else JSONArray().put(
            JSONObject().put("id", "phone_number").put("name", "Phone number").put("type", "phone_number").put("pattern", "").put("options", JSONArray())))
        .put("display", display).put("displayData", data).toString()

    @Test
    fun theStepFormIsOnTheTokensAndItsButtonsOnTheAccent() {
        useFake(FakeEngineApi())
        val step = Step("user_input", "2 attempts left", "", "", "", emptyList(), listOf(Field("pin", "PIN", emptyList())))
        launch<LogActivity>().use { screen ->
            screen.onActivity { activity ->
                activity.setContentView(FrameLayout(activity).apply { addView(stepForm(activity, step) {}) })
            }
            shows("2 attempts left")
            screen.onActivity { activity ->
                val root = activity.window.decorView
                val label = ScreenRules.views(root).filterIsInstance<TextView>().first { it.text == "2 attempts left" }
                assertEquals(sp(label, 16f), label.textSize, 0.5f)
                assertEquals((label.parent as View).paddingLeft.toFloat(), dp(label, 16f), 1f)
                val skip = ScreenRules.views(root).filterIsInstance<Button>().first { it.text == "Skip history" }
                // Submit PIN is the step's one filled action; skipping sits beside it, tonal (see OneActionTest).
                assertEquals(palette().accentContainer, ScreenRules.fillOf(skip))
                // Submit starts off disabled: flat and muted, not just dimmed
                val submit = ScreenRules.views(root).filterIsInstance<Button>().first { it.text == "Submit PIN" }
                assertTrue(!submit.isEnabled)
                assertTrue(PaletteGenerator.contrast(submit.textColors.getColorForState(intArrayOf(-android.R.attr.state_enabled), 0), palette().surfaceContainerHigh) >= PaletteGenerator.TEXT)
                ScreenRules.check(root)
            }
        }
    }

    @Test
    fun theWhatsAppCodeIsLargeWrapsAndIsSpoken() {
        val messenger = FakeEngineApi()
        val wa1 = FakeEngineApi().apply {
            isLoggedIn = false
            loginSteps.addAll(listOf({ waStep("user_input") }, { waStep("display_and_wait", "code", "ABCD1234") }))
            whileWaiting = { Thread.sleep(60_000) }
        }
        useWhatsApp(messenger, "whatsapp1" to wa1)
        ActivityScenario.launch<WhatsAppLoginActivity>(WhatsAppLoginActivity.intent(context, "whatsapp1")).use { screen ->
            eventually { onView(withId(R.id.wa_number)).perform(replaceText("+48123456789")) }
            screen.onActivity { ScreenRules.check(it.window.decorView) }
            onView(withId(R.id.wa_get_code)).perform(click())
            shows("ABCD-1234")
            screen.onActivity { activity ->
                val code = activity.findViewById<TextView>(R.id.wa_code)
                assertEquals(sp(code, 32f), code.textSize, 0.5f)
                assertTrue(code.isTextSelectable)
                // wide enough to be on one line here and never wider than the screen
                assertTrue(code.width <= (code.parent as View).width)
                assertEquals(dp(code, 16f), (code.parent as View).paddingLeft.toFloat(), 1f)
                ScreenRules.check(activity.window.decorView)
            }
        }
    }

    @Test
    fun theWhatsAppNumberStepButtonIsOnTheAccent() {
        val wa1 = FakeEngineApi().apply { isLoggedIn = false }
        useWhatsApp(FakeEngineApi(), "whatsapp1" to wa1)
        ActivityScenario.launch<WhatsAppLoginActivity>(WhatsAppLoginActivity.intent(context, "whatsapp1")).use { screen ->
            shows("Get code")
            screen.onActivity { assertEquals(palette().accent, ScreenRules.fillOf(it.findViewById<Button>(R.id.wa_get_code))) }
        }
    }

    @Test
    fun theTelegramFormIsOnTheTokens() {
        useFake(FakeEngineApi())
        launch<LogActivity>().use { screen ->
            screen.onActivity { activity ->
                val view = LayoutInflater.from(activity).inflate(R.layout.telegram_login, null) as ViewGroup
                for (v in ScreenRules.views(view)) if (v.id != View.NO_ID) v.visibility = View.VISIBLE
                (view.findViewById<TextView>(R.id.tg_error)).text = "Wrong code"
                (view.findViewById<Button>(R.id.tg_submit)).text = "Next"
                activity.setContentView(view)
            }
            shows("Log in to Telegram")
            screen.onActivity { activity ->
                val view = activity.findViewById<View>(R.id.tg_title).parent as View
                assertTrue(activity.findViewById<TextView>(R.id.tg_title).isAccessibilityHeading)
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById<Button>(R.id.tg_submit)))
                // the error is a banner with its own container colour, readable
                val error = activity.findViewById<TextView>(R.id.tg_error)
                assertTrue(PaletteGenerator.contrast(error.currentTextColor, (error.background as android.graphics.drawable.ColorDrawable).color) >= PaletteGenerator.TEXT)
                assertTrue(view.isShown)
                for (e in ScreenRules.views(view).filterIsInstance<EditText>()) assertTrue(e.height >= dp(e, 48f) - 1)
            }
        }
    }
}
