package dev.polymatheiia.pigeon

import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The banners above every screen: said in words, readable, announced, and with a 48 dp way to act. */
class HaltBannerLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello", 1000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF0F766E.toInt()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)
    private fun fillOf(view: View) = (view.background as ColorDrawable).color

    @Test
    fun theHaltBannerIsInWordsReadableAndAnnounced() {
        fake.halt("meta-block")
        launch<NewChatActivity>().use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val halt = activity.findViewById<TextView>(R.id.halt)
                    assertTrue(halt.isShown)
                    assertTrue(halt.text.toString(), halt.text.endsWith("Details: meta-block"))
                    assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, halt.resources.displayMetrics), halt.textSize, 0.5f)
                    assertTrue(PaletteGenerator.contrast(halt.currentTextColor, fillOf(halt)) >= PaletteGenerator.TEXT)
                    assertEquals(palette().dangerContainer, fillOf(halt))
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, halt.accessibilityLiveRegion)
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, activity.findViewById<View>(R.id.error).accessibilityLiveRegion)
                }
            }
        }
    }

    @Test
    fun theChatListsOneLineAndTheButtonInSettingsMeetTheFloors() {
        fake.reconnectable = true
        fake.haltedCode = "offline"
        launch<ChatListActivity>().use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val line = activity.findViewById<TextView>(R.id.networks_line)
                    assertTrue(line.isShown)
                    assertEquals("Messenger stopped. See Accounts.", line.text.toString())
                    assertTrue(PaletteGenerator.contrast(line.currentTextColor, fillOf(line)) >= PaletteGenerator.TEXT)
                    ScreenRules.check(activity.window.decorView)
                }
            }
        }
        launch<AccountsActivity>().use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val reconnect = ScreenRules.views(activity.window.decorView).filterIsInstance<Button>().first { it.text == "Reconnect Messenger" }
                    assertEquals(palette().accentContainer, ScreenRules.fillOf(reconnect))
                    assertTrue(reconnect.height >= 48 * activity.resources.displayMetrics.density)
                }
            }
        }
    }

    @Test
    fun anOtherNetworksStopIsABannerToo() {
        val other = FakeSource().apply { addChat("f1", "Anna"); addStored("f1", "f-m1", "hi", 3000) }
        useFake(fake, other)
        other.currentState = SourceState(stopped = "ban")
        launch<AccountsActivity>().use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val banner = ScreenRules.views(activity.window.decorView).filterIsInstance<TextView>().first { it.text.endsWith("Details: ban") }
                    assertEquals(palette().dangerContainer, fillOf(banner))
                    assertTrue(PaletteGenerator.contrast(banner.currentTextColor, fillOf(banner)) >= PaletteGenerator.TEXT)
                }
            }
        }
    }
}
