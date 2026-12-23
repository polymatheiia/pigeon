package dev.polymatheiia.pigeon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class BackgroundPictureTest {
    private val source = File(context.cacheDir, "gallery.png")

    @Before @After
    fun clean() {
        BackgroundPicture.remove(context)
        source.delete()
    }

    private fun gallery(width: Int, height: Int) {
        source.outputStream().use { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun aPictureIsDecodedOffTheMainThreadOnceAndKeptForTheSameFile() {
        gallery(400, 200)
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(source)))
        assertNull("nothing is decoded yet", BackgroundPicture.cached(context, 321))
        val main = android.os.Looper.getMainLooper()
        val latch = java.util.concurrent.CountDownLatch(1)
        var first: Bitmap? = null
        var onMain = false
        BackgroundPicture.loadAsync(context, 321) { first = it; onMain = android.os.Looper.myLooper() == main; latch.countDown() }
        assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("the callback is on the main thread", onMain)
        assertNotNull(first)
        assertSame("the same file is not decoded twice", first, BackgroundPicture.cached(context, 321))
        // A new picture is another file state: the old bitmap is not handed out for it.
        Thread.sleep(1100)
        gallery(200, 100)
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(source)))
        assertNull(BackgroundPicture.cached(context, 321))
        val second = java.util.concurrent.CountDownLatch(1)
        var again: Bitmap? = null
        BackgroundPicture.loadAsync(context, 321) { again = it; second.countDown() }
        assertTrue(second.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(200, again!!.width)
        var none: Bitmap? = first
        BackgroundPicture.remove(context)
        BackgroundPicture.loadAsync(context, 321) { none = it }
        assertNull(none)
    }

    @Test
    fun aPictureIsCopiedIntoAppStorageAndScaledDown() {
        gallery(4000, 2000)
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(source)))
        val file = BackgroundPicture.file(context)
        assertTrue(file.startsWith(context.filesDir))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        assertTrue(file.name, file.name.endsWith(Vault.SUFFIX))
        contentOf(file.path).let { BitmapFactory.decodeByteArray(it, 0, it.size, bounds) }
        assertTrue("${bounds.outWidth}", bounds.outWidth in 1000..2000)
        // the copy stays when the gallery's file goes
        source.delete()
        assertTrue(BackgroundPicture.exists(context))
        assertEquals(bounds.outWidth, BackgroundPicture.load(context, 4000)!!.width)
    }

    @Test
    fun aPlainPictureOfAnOlderVersionIsShownAndSealed() {
        val old = File(context.filesDir, "background.jpg")
        old.outputStream().use { Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        assertTrue(BackgroundPicture.exists(context))
        assertEquals(300, BackgroundPicture.load(context, 4000)!!.width)
        assertFalse(old.exists())
        assertTrue(BackgroundPicture.exists(context))
        assertEquals(300, BackgroundPicture.load(context, 4000)!!.width)
        // Removing takes either.
        old.writeText("plain")
        BackgroundPicture.remove(context)
        assertFalse(old.exists())
        assertFalse(BackgroundPicture.exists(context))
    }

    @Test
    fun aPictureThatCannotBeReadChangesNothing() {
        gallery(100, 100)
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(source)))
        val before = BackgroundPicture.file(context).readBytes()
        source.writeText("not a picture")
        assertFalse(BackgroundPicture.save(context, Uri.fromFile(source)))
        assertFalse(BackgroundPicture.save(context, Uri.fromFile(File(context.cacheDir, "missing"))))
        assertEquals(before.toList(), BackgroundPicture.file(context).readBytes().toList())
        BackgroundPicture.remove(context)
        assertFalse(BackgroundPicture.exists(context))
    }
}
