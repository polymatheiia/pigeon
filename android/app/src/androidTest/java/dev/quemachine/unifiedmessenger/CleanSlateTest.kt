package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanSlateTest {
    /**
     * Not putSetting: that also waits for this process's resources to show the font scale, which a process with no
     * screen open may take long to be told (it failed in full runs). This test reads the setting, not a screen.
     */
    private fun shellPut(value: String) {
        shell("settings put system font_scale $value")
        // The value read is in the message: this failed once in a full run, only in the finally, and said nothing about what it saw.
        eventually { shell("settings get system font_scale").trim().let { now -> check(now.toFloatOrNull() == value.toFloat()) { "font_scale is $now, not $value yet" } } }
    }

    @Test
    fun aSettingThatWasNeverWrittenIsNormalAndOneThatWasChangedIsFound() {
        // Read in-process, with no shell: an unset value is the default, which is the normal one.
        // putSetting waits until the shell and the resources show the value; the in-process read is a cache of its own
        // that the system updates a moment later, so it is waited for too.
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
        try {
            shellPut("1.3")
            eventually { assertEquals("1.3", CleanSlate.dirtySystem().toMap()["font_scale"]) }
        } finally {
            shellPut("1.0")
        }
        eventually { assertTrue(CleanSlate.dirtySystem().none { it.first == "font_scale" }) }
    }
}
