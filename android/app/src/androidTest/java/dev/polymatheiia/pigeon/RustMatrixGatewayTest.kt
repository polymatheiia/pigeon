package dev.polymatheiia.pigeon

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** The real gateway where no server is needed; [MatrixServerTest] has the rest. */
class RustMatrixGatewayTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir = File(context.cacheDir, "matrix-gateway")

    @After fun clean() {
        dir.deleteRecursively()
    }

    /** Its key is cleared and its directory may be wiped: a late call must not make a client of those. */
    @Test fun aClosedGatewayMakesNoClient() {
        dir.deleteRecursively()
        val gateway = RustMatrixGateway(context, "http://127.0.0.1:1", dir, ByteArray(32) { 1 })
        gateway.close()
        assertThrows(IllegalStateException::class.java) { gateway.probe() }
        assertFalse(File(dir, "data").exists())
    }
}
