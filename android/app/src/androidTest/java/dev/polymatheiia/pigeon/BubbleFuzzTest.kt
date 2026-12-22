package dev.polymatheiia.pigeon

import android.view.ContextThemeWrapper
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** A bubble is narrowed to its text after the text was laid out: whatever the text, nothing of it may be cut off or lie under the time. */
class BubbleFuzzTest {
    private val words = listOf(
        "a", "to", "jest", "Zażółć", "gęślą", "jaźń", "https://example.com/a/very/long/path?with=query&and=more", "👨‍👩‍👧‍👦", "🙂",
        "Donaudampfschifffahrtsgesellschaft", "x".repeat(80), "—", "ok.", "12:30", "\n", "\n\n", "  ", "مرحبا", "שלום", "日本語のテキスト", "WWW", "iiii",
    )

    @Test
    fun noTextIsCutOffOrUnderTheTime() {
        val random = Random(7)
        val problems = mutableListOf<String>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            for (scale in listOf(1f, 1.3f, 2f)) {
                val config = android.content.res.Configuration(context.resources.configuration).apply { fontScale = scale }
                val themed = ContextThemeWrapper(context.createConfigurationContext(config), context.applicationInfo.theme)
                val row = View.inflate(themed, R.layout.message, null)
                val body = row.findViewById<TextView>(R.id.body)
                val meta = row.findViewById<View>(R.id.meta)
                val time = row.findViewById<TextView>(R.id.time)
                val holder = FrameLayout(themed).apply { addView(row) }
                repeat(1500) {
                    body.text = (1..random.nextInt(1, 25)).joinToString(" ") { words.random(random) }
                    time.text = listOf("09:41", "9:41 AM", "09:41 · Messenger").random(random)
                    val width = random.nextInt(600, 1100)
                    holder.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                    holder.layout(0, 0, width, holder.measuredHeight)
                    val layout = body.layout
                    val what = "scale $scale width $width: ${body.text.toString().replace("\n", "⏎")}"
                    if (layout.height > body.height - body.paddingTop - body.paddingBottom) problems += "cut off, $what"
                    val last = layout.lineCount - 1
                    val bottomOfText = body.top + body.paddingTop + layout.height
                    if (meta.top < bottomOfText) {
                        val from = body.left + body.paddingLeft + layout.getLineLeft(last)
                        val to = body.left + body.paddingLeft + layout.getLineRight(last)
                        if (meta.left < to && meta.right > from) problems += "under the time, $what"
                        if (meta.top < body.top + body.paddingTop + layout.getLineTop(last) - 1 && last > 0) {
                            val above = body.left + body.paddingLeft + layout.getLineRight(last - 1)
                            if (meta.left < above && meta.height <= body.height) problems += "time into the line above, $what"
                        }
                    }
                    if (meta.right > (meta.parent as View).width || meta.bottom > (meta.parent as View).height) problems += "time outside the bubble, $what"
                }
            }
        }
        assertTrue("${problems.size} problems:\n" + problems.take(12).joinToString("\n"), problems.isEmpty())
    }
}
