package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanSlateTest {
    @Test
    fun aSettingThatWasNeverWrittenIsNormalAndOneThatWasChangedIsFound() {
        // Read in-process, with no shell: an unset value is the default, which is the normal one.
        val before = CleanSlate.dirtySystem().toMap()
        try {
            putSetting("system", "font_scale", "1.3")
            assertEquals("1.3", CleanSlate.dirtySystem().toMap()["font_scale"])
        } finally {
            putSetting("system", "font_scale", "1.0")
        }
        assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" })
    }
}
