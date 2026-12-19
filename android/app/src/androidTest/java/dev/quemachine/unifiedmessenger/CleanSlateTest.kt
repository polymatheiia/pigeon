package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanSlateTest {
    @Test
    fun aSettingThatWasNeverWrittenIsNormalAndOneThatWasChangedIsFound() {
        // Read in-process, with no shell: an unset value is the default, which is the normal one.
        // putSetting waits until the shell and the resources show the value; the in-process read is a cache of its own
        // that the system updates a moment later, so it is waited for too.
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
        try {
            putSetting("system", "font_scale", "1.3")
            eventually { assertEquals("1.3", CleanSlate.dirtySystem().toMap()["font_scale"]) }
        } finally {
            putSetting("system", "font_scale", "1.0")
        }
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
    }
}
