package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class LookTest {
    @get:Rule val permission = notifications()

    @Before
    fun setUp() {
        AppSettings(context).clear()
        useFake(FakeEngineApi())
    }

    @After
    fun tearDown() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun night(c: Configuration) = c.uiMode and Configuration.UI_MODE_NIGHT_MASK

    @Test
    fun theOverrideChangesOnlyTheNightBitsAndTheTextSize() {
        val system = Configuration().apply { uiMode = Configuration.UI_MODE_TYPE_NORMAL or Configuration.UI_MODE_NIGHT_NO; fontScale = 1.15f }
        val settings = AppSettings(context)
        assertEquals(Configuration.UI_MODE_NIGHT_NO, night(Look.configure(system, settings)))
        assertEquals(1.15f, Look.configure(system, settings).fontScale, 0.001f)
        settings.theme = ThemeChoice.DARK
        settings.textPercent = 130
        val dark = Look.configure(system, settings)
        assertEquals(Configuration.UI_MODE_NIGHT_YES, night(dark))
        assertEquals(Configuration.UI_MODE_TYPE_NORMAL, dark.uiMode and Configuration.UI_MODE_TYPE_MASK)
        assertEquals(1.15f * 1.3f, dark.fontScale, 0.001f)
        settings.theme = ThemeChoice.LIGHT
        assertEquals(Configuration.UI_MODE_NIGHT_NO, night(Look.configure(system.apply { uiMode = Configuration.UI_MODE_NIGHT_YES }, settings)))
    }

    @Test
    fun aScreenOpenedAfterTheChoiceHasTheChosenThemeAndTextSize() {
        val settings = AppSettings(context)
        settings.theme = ThemeChoice.DARK
        ActivityScenario.launch(ChatListActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertEquals(Configuration.UI_MODE_NIGHT_YES, night(it.resources.configuration))
            }
        }
        settings.theme = ThemeChoice.LIGHT
        settings.textPercent = 150
        val system = context.resources.configuration.fontScale
        ActivityScenario.launch(ChatListActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertEquals(Configuration.UI_MODE_NIGHT_NO, night(it.resources.configuration))
                assertEquals(system * 1.5f, it.resources.configuration.fontScale, 0.01f)
            }
        }
    }
}
