package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertFalse(settings.lockScreenText)
        // Sealed, and no names in notifications, until the owner says otherwise.
        assertTrue(settings.hideScreens)
        assertFalse(settings.lockedNotificationText)
    }

    @Test
    fun theLockScreenChoiceIsNeverBackedUpOrRestored() {
        settings.lockScreenText = true
        assertEquals(emptyMap<String, String>(), settings.export())
        settings.clear()
        // Not even from a backup that has it (made by an older version).
        settings.import(mapOf(AppSettings.BACKUP_KEY to """{"lockScreenText":true}"""))
        assertFalse(settings.lockScreenText)
        assertEquals(emptyMap<String, String>(), settings.export())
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

    @Test
    fun aBackupEntryOfTheWrongTypeIsDroppedAndNoGetterThrows() {
        settings.import(mapOf(AppSettings.BACKUP_KEY to """{"text":"x","accent":"y","net_telegram":"z","radius":true,"bgDim":"9","networkColours":3,"theme":4,"density":false,"unknown":1}"""))
        assertDefaults()
        // a value that is already stored in the wrong type (an older build, a hand edit) is not fatal either
        val prefs = context.getSharedPreferences(AppSettings.FILE, android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("text", "130").putString("accent", "red").putString("net_telegram", "z").putString("radius", "5")
            .putString("bgDim", "5").putString("bgColour", "1").putString("networkColours", "yes").commit()
        assertDefaults()
    }

    @Test
    fun aBackupDropsAChoiceNoEnumHasAndExportsOnlyWhatTheSchemaKnows() {
        settings.import(mapOf(AppSettings.BACKUP_KEY to """{"theme":"PURPLE","icon":"RED","density":"SPACIOUS","radius":999,"text":7}"""))
        // The one valid entry is in; the others were never stored.
        val prefs = context.getSharedPreferences(AppSettings.FILE, android.content.Context.MODE_PRIVATE)
        assertEquals(setOf("density"), prefs.all.keys)
        // A key that is no setting is not carried to the next phone.
        prefs.edit().putInt("leftover", 1).putString("net_nowhere", "x").commit()
        assertEquals(setOf("density"), org.json.JSONObject(settings.export().getValue(AppSettings.BACKUP_KEY)).keys().asSequence().toSet())
    }

    @Test
    fun theSchemaListsEverySettingOnce() {
        val keys = AppSettings.SCHEMA.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(
            setOf("theme", "accent", "networkColours", "text", "radius", "density", "bgKind", "bgColour", "bgDim", "lockScreenText", "appLock", "lockedNotificationText", "hideScreens", "matrixReadReceipts", "matrixTyping", "matrixOnlyVerified"),
            keys.toSet(),
        )
    }

    @Test
    fun theMatrixSwitchesStartAsTheDesignHasThem() {
        assertTrue(settings.matrixReadReceipts)
        assertFalse(settings.matrixTyping)
        assertTrue(settings.matrixOnlyVerified)
        // What tells others more is not brought back by a restore.
        settings.matrixTyping = true
        settings.matrixOnlyVerified = false
        settings.matrixReadReceipts = false
        val exported = org.json.JSONObject(settings.export().getValue(AppSettings.BACKUP_KEY)).keys().asSequence().toSet()
        assertEquals(setOf("matrixReadReceipts"), exported)
    }

    private fun assertDefaults() {
        assertEquals(ThemeChoice.SYSTEM, settings.theme)
        assertEquals(PaletteGenerator.DEFAULT_ACCENT, settings.accent)
        assertFalse(settings.networkColours)
        assertNull(settings.networkColour("telegram"))
        assertEquals(100, settings.textPercent)
        assertEquals(AppSettings.DEFAULT_RADIUS, settings.bubbleRadiusDp)
        assertEquals(Density.COMFORTABLE, settings.density)
        assertEquals(0, settings.backgroundColour)
        assertEquals(AppSettings.DEFAULT_DIM, settings.dimPercent)
    }
}
