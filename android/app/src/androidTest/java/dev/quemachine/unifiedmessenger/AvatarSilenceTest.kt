package dev.quemachine.unifiedmessenger

import android.view.View
import android.widget.ImageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A picture that only repeats the name beside it says nothing: a screen reader skips it instead of saying "Profile picture" on every row. */
class AvatarSilenceTest {
    private fun inflate(layout: Int) = View.inflate(context, layout, null)

    @Test
    fun theAvatarsInRowsAreLeftOutOfWhatIsSpoken() {
        val ids = mapOf(R.layout.chat_row to listOf(R.id.picture), R.layout.suggestion_row to listOf(R.id.picture_a, R.id.picture_b))
        for ((layout, pictures) in ids) for (id in pictures) {
            val view = inflate(layout).findViewById<ImageView>(id)
            assertNull("$id has no description", view.contentDescription)
            assertEquals("$id is not important", View.IMPORTANT_FOR_ACCESSIBILITY_NO, view.importantForAccessibility)
        }
    }
}
