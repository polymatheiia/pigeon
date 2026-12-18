package dev.quemachine.unifiedmessenger

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class AppSettingsTest {
    private val settings get() = AppSettings(context)

    @Before @After
    fun clear() = AppSettings(context).clear()

    @Test
    fun theDefaultsAreTheDocumentedOnes() {
        assertEquals(ThemeChoice.SYSTEM, settings.theme)
        assertEquals(PaletteGenerator.DEFAULT_ACCENT, settings.accent)
        assertFalse(settings.networkColours)
        assertNull(settings.networkColour("telegram"))
        assertEquals(100, settings.textPercent)
        assertEquals(AppSettings.DEFAULT_RADIUS, settings.bubbleRadiusDp)
        assertEquals(Density.COMFORTABLE, settings.density)
        assertEquals(BackgroundKind.NONE, settings.backgroundKind)
        assertEquals(AppIcon.BLUE, settings.icon)
    }

    @Test
    fun everyChoiceSurvivesANewInstance() {
        settings.apply {
            theme = ThemeChoice.DARK
            accent = 0xFF884400.toInt()
            networkColours = true
            setNetworkColour("telegram", 0xFF0055AA.toInt())
            textPercent = 130
            bubbleRadiusDp = 20
            density = Density.COMPACT
            backgroundKind = BackgroundKind.COLOUR
            backgroundColour = 2
            dimPercent = 55
            icon = AppIcon.GRAPHITE
        }
        val again = settings
        assertEquals(ThemeChoice.DARK, again.theme)
        assertEquals(0xFF884400.toInt(), again.accent)
        assertEquals(true, again.networkColours)
        assertEquals(0xFF0055AA.toInt(), again.networkColour("telegram"))
        assertNull(again.networkColour("whatsapp"))
        assertEquals(130, again.textPercent)
        assertEquals(20, again.bubbleRadiusDp)
        assertEquals(Density.COMPACT, again.density)
        assertEquals(BackgroundKind.COLOUR, again.backgroundKind)
        assertEquals(2, again.backgroundColour)
        assertEquals(55, again.dimPercent)
        assertEquals(AppIcon.GRAPHITE, again.icon)
        again.setNetworkColour("telegram", null)
        assertNull(settings.networkColour("telegram"))
    }

    @Test
    fun damagedValuesFallBackInsteadOfBreaking() {
        val prefs = context.getSharedPreferences(AppSettings.FILE, android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("theme", "PURPLE").putInt("radius", 900).putInt("text", 7).putInt("bgColour", 99).putInt("bgDim", -4).commit()
        assertEquals(ThemeChoice.SYSTEM, settings.theme)
        assertEquals(AppSettings.MAX_RADIUS, settings.bubbleRadiusDp)
        assertEquals(85, settings.textPercent)
        assertEquals(Backgrounds.HUES.size - 1, settings.backgroundColour)
        assertEquals(0, settings.dimPercent)
    }

    @Test
    fun aBackupCarriesTheChoicesAndRestoreKeepsWhatIsAlreadyChosen() {
        settings.apply { theme = ThemeChoice.LIGHT; density = Density.SPACIOUS; backgroundKind = BackgroundKind.PICTURE }
        val exported = settings.export()
        settings.clear()
        settings.density = Density.COMPACT
        settings.import(exported)
        assertEquals(ThemeChoice.LIGHT, settings.theme)
        // already chosen here: kept
        assertEquals(Density.COMPACT, settings.density)
        // the picture is a file that is not in the backup
        assertEquals(BackgroundKind.NONE, settings.backgroundKind)
    }

    @Test
    fun nothingChosenExportsNothingAndGarbageImportsNothing() {
        assertEquals(emptyMap<String, String>(), settings.export())
        settings.import(mapOf(AppSettings.BACKUP_KEY to "not json"))
        settings.import(mapOf("other" to "x"))
        assertEquals(ThemeChoice.SYSTEM, settings.theme)
    }
}
