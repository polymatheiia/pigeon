package dev.quemachine.unifiedmessenger

import android.widget.ImageView
import org.junit.Assert.assertEquals
import org.junit.Test

class PicturesTest {
    private fun png(name: String) = java.io.File(context.cacheDir, name).also { file ->
        android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
            .apply { file.outputStream().use { compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } }
    }

    @Test
    fun everyScreenThatWantsAPictureIsToldWhenItArrivesAndOnlyWhileItListens() {
        val other = FakeSource().apply {
            addChat("f1", "Anna")
            addChat("f2", "Bob")
            pictures["f1"] = png("one.png").path
            pictures["f2"] = png("two.png").path
        }
        useFake(FakeEngineApi(), other)
        openEngine()
        Pictures.reset()
        var first = 0
        var second = 0
        Pictures.listen("first") { first++ }
        Pictures.listen("second") { second++ }
        try {
            Pictures.show(context, ImageView(context), ChatKey("fake", "f1"))
            eventually { assertEquals(1 to 1, first to second) }
            Pictures.unlisten("first")
            Pictures.show(context, ImageView(context), ChatKey("fake", "f2"))
            eventually { assertEquals(1 to 2, first to second) }
        } finally {
            Pictures.unlisten("first")
            Pictures.unlisten("second")
        }
    }
}
