package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

/** colors.xml and values-night/colors.xml are what the generator makes for the default accent. */
class PaletteResourcesTest {
    private fun check(dark: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(context.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        val themed = context.createConfigurationContext(config)
        val expected = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, dark) as PaletteResult.Ok).palette.tokens()
        val wrong = mutableListOf<String>()
        for ((name, colour) in expected) {
            val id = themed.resources.getIdentifier(name, "color", themed.packageName)
            val actual = if (id == 0) null else themed.resources.getColor(id, null)
            if (actual != colour) wrong += "<color name=\"$name\">#%08X</color>".format(colour)
        }
        assertTrue("${if (dark) "values-night" else "values"}/colors.xml should have:\n" + expected.entries.joinToString("\n") { "    <color name=\"${it.key}\">#%08X</color>".format(it.value) }, wrong.isEmpty())
    }

    @Test
    fun lightColorsAreTheGeneratedPalette() = check(dark = false)

    @Test
    fun nightColorsAreTheGeneratedPalette() = check(dark = true)
}
