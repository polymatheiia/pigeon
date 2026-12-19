package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.graphics.Bitmap
import android.view.View
import android.widget.ImageView
import androidx.core.graphics.ColorUtils

/**
 * What is behind the messages of a thread screen: the plain surface, a colour, or the owner's picture under its cover.
 * The picture is read and decoded off the main thread, so each ask is numbered and only the last one is shown.
 */
internal class ThreadBackgroundController(private val screen: Activity) {
    private var ask = 0

    fun apply(look: ThreadLook) {
        val p = look.palette
        val area = screen.findViewById<View>(R.id.thread_area)
        val picture = screen.findViewById<ImageView>(R.id.thread_background)
        val cover = screen.findViewById<View>(R.id.thread_cover)
        val plan = look.background
        if (plan is ThreadBackground.Picture) {
            // Until the picture is there the plain surface shows.
            area.setBackgroundColor(p.surface)
            cover.setBackgroundColor(ColorUtils.setAlphaComponent(p.surface, Math.round(plan.cover * 255 / 100f)))
            fun put(bitmap: Bitmap?) {
                if (bitmap == null) {
                    picture.setImageDrawable(null); picture.visibility = View.GONE; cover.visibility = View.GONE
                } else {
                    picture.setImageBitmap(bitmap); picture.visibility = View.VISIBLE; cover.visibility = View.VISIBLE
                }
            }
            val now = BackgroundPicture.cached(screen, EDGE)
            if (now != null) {
                put(now)
            } else {
                put(null)
                val asked = ++ask
                BackgroundPicture.loadAsync(screen, EDGE) { bitmap -> if (!screen.isDestroyed && asked == ask) put(bitmap) }
            }
        } else {
            // A picture still being read must not arrive over a plain colour.
            ask++
            area.setBackgroundColor((plan as? ThreadBackground.Plain)?.colour ?: p.surface)
            picture.setImageDrawable(null)
            picture.visibility = View.GONE
            cover.visibility = View.GONE
        }
    }

    private companion object {
        /** The longest edge of the background picture as it is drawn behind the messages. */
        const val EDGE = 1200
    }
}
