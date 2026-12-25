package dev.polymatheiia.pigeon

import org.junit.Assert.assertFalse
import org.junit.Test

/** The emulator is x86_64, which the SimpleX core is not built for: the app has to do without it, not crash. */
class SimplexNativeTest {
    @Test
    fun aPhoneWithoutTheCoreLoadsNothing() {
        assertFalse(SimplexNative.present)
        assertFalse(SimplexNative.load())
    }
}
