package dev.quemachine.unifiedmessenger

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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
    fun aPictureIsCopiedIntoAppStorageAndScaledDown() {
        gallery(4000, 2000)
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(source)))
        val file = BackgroundPicture.file(context)
        assertTrue(file.startsWith(context.filesDir))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        assertTrue("${bounds.outWidth}", bounds.outWidth in 1000..2000)
        // the copy stays when the gallery's file goes
        source.delete()
        assertTrue(BackgroundPicture.exists(context))
        assertEquals(bounds.outWidth, BackgroundPicture.load(context, 4000)!!.width)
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
