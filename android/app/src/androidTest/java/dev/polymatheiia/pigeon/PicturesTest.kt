package dev.polymatheiia.pigeon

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

    @Test
    fun theInitialIsTheFirstLetterOrDigitOfTheName() {
        val names = mapOf("anna" to "A", "🌸 Żaneta" to "Ż", "+48 600" to "4", "(no name)" to "N", "𐐨x" to "𐐀", "🌸" to "?", "" to "?")
        assertEquals(names, names.mapValues { initialOf(it.key) })
    }

    @Test
    fun aPictureTakesThePlaceOfTheInitial() {
        val other = FakeSource().apply {
            addChat("f1", "Anna")
            pictures["f1"] = png("one.png").path
        }
        useFake(FakeEngineApi(), other)
        openEngine()
        Pictures.reset()
        val view = ImageView(context)
        val initial = InitialDrawable("A", ListLook.of(context).palette)
        var arrived = 0
        Pictures.listen("owner") { arrived++ }
        try {
            Pictures.show(context, view, ChatKey("fake", "f1"), initial)
            assertEquals(initial, view.drawable)
            assertEquals(android.view.View.VISIBLE, view.visibility)
            eventually { assertEquals(1, arrived) }
            Pictures.show(context, view, ChatKey("fake", "f1"), initial)
            assertEquals(android.graphics.drawable.BitmapDrawable::class.java, view.drawable.javaClass)
        } finally {
            Pictures.unlisten("owner")
        }
    }

    @Test
    fun aPictureAskedForTooFastIsAskedAgainButAnotherFailureIsNot() {
        val other = FakeSource().apply {
            addChat("f1", "Anna")
            addChat("f2", "Bob")
            pictures["f1"] = png("one.png").path
            pictures["f2"] = png("two.png").path
        }
        useFake(FakeEngineApi(), other)
        openEngine()
        Pictures.reset()
        var arrived = 0
        Pictures.listen("owner") { arrived++ }
        try {
            other.pictureError = "the profile picture could not be fetched: ${dev.polymatheiia.pigeon.mobile.Mobile.ErrCodePictureRate}: asked too fast, try later"
            Pictures.show(context, ImageView(context), ChatKey("fake", "f1"))
            eventually { assertEquals(listOf("f1"), other.pictureAsks.toList()) }
            engineIdle()
            // The engine's limiter is a wait, not a verdict on the picture: the next time it is on screen it is asked for.
            other.pictureError = null
            Pictures.show(context, ImageView(context), ChatKey("fake", "f1"))
            eventually { assertEquals(1, arrived) }
            assertEquals(listOf("f1", "f1"), other.pictureAsks.toList())

            // A real failure is not asked again at once.
            other.pictureError = "the profile picture could not be fetched"
            Pictures.show(context, ImageView(context), ChatKey("fake", "f2"))
            eventually { assertEquals(listOf("f1", "f1", "f2"), other.pictureAsks.toList()) }
            engineIdle()
            other.pictureError = null
            Pictures.show(context, ImageView(context), ChatKey("fake", "f2"))
            engineIdle()
            assertEquals(listOf("f1", "f1", "f2"), other.pictureAsks.toList())

            // It may only have been a lost connection: asked once more after half an hour.
            val later = android.os.SystemClock.elapsedRealtime() + 31 * 60 * 1000L
            Pictures.now = { later }
            Pictures.show(context, ImageView(context), ChatKey("fake", "f2"))
            eventually { assertEquals(2, arrived) }
            assertEquals(listOf("f1", "f1", "f2", "f2"), other.pictureAsks.toList())

            // The engine still connecting or halted gives its own error as it is: not a verdict on the picture either.
            for (raw in listOf("still connecting", "stopped after an account warning")) {
                other.pictureAsks.clear()
                Pictures.reset()
                other.pictureError = raw
                Pictures.show(context, ImageView(context), ChatKey("fake", "f1"))
                eventually { assertEquals(listOf("f1"), other.pictureAsks.toList()) }
                engineIdle()
                other.pictureError = null
                Pictures.show(context, ImageView(context), ChatKey("fake", "f1"))
                eventually { assertEquals(listOf("f1", "f1"), other.pictureAsks.toList()) }
                engineIdle()
            }
        } finally {
            Pictures.unlisten("owner")
        }
    }
}
