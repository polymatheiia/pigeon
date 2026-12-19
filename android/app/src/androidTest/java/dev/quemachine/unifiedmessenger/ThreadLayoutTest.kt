package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** What sits behind the messages, the bars around them, and how the screen can be reached without a touch. */
class ThreadLayoutTest {
    @get:Rule val permission = notifications()

    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        pageSize = 2
        addChat("c1", "Bob Example")
        add("c1", "m1", "one", now - 700_000)
        add("c1", "m2", "two", now - 600_000)
        add("c1", "m3", "three", now - 500_000)
        add("c1", "m4", "four", now - 400_000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        BackgroundPicture.remove(context)
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        BackgroundPicture.remove(context)
        Engine.reset()
    }

    private fun open(): ActivityScenario<ThreadActivity> =
        ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)

    /** The surface of the default accent, literally (colors.xml), not what the screen's own code computes. */
    private val surface get() = if (night) 0xFF14161A.toInt() else 0xFFFBFBFC.toInt()

    private fun <T> ActivityScenario<ThreadActivity>.read(block: (ThreadActivity) -> T): T {
        var out: T? = null
        onActivity { out = block(it) }
        @Suppress("UNCHECKED_CAST")
        return out as T
    }

    private fun colourOf(view: View) = (view.background as ColorDrawable).color

    private fun writePicture() {
        val bitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        BackgroundPicture.file(context).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    @Test
    fun withNoChoiceTheMessagesSitOnTheSurface() {
        open().use { screen ->
            shows("four")
            // Literal colours of the default accent (colors.xml), not what the screen's own code computes: a wrong palette must fail.
            assertEquals(surface, screen.read { colourOf(it.findViewById(R.id.thread_area)) })
            assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.thread_background).visibility })
        }
    }

    @Test
    fun aChosenColourIsTheBackgroundAndStaysReadable() {
        AppSettings(context).apply { backgroundKind = BackgroundKind.COLOUR; backgroundColour = 1 }
        open().use { screen ->
            shows("four")
            val p = palette()
            val shown = screen.read { colourOf(it.findViewById(R.id.thread_area)) }
            // Literal Sky of the default accent: the first tint that keeps every text colour of the palette readable.
            assertEquals(if (night) 0xFF162C3B.toInt() else 0xFFE1ECF4.toInt(), shown)
            assertTrue(PaletteGenerator.contrast(p.onSurface, shown) >= PaletteGenerator.TEXT)
            assertTrue(PaletteGenerator.contrast(p.muted, shown) >= PaletteGenerator.TEXT)
        }
    }

    @Test
    fun aPictureIsDrawnUnderACoverNeverBelowTheMinimum() {
        writePicture()
        AppSettings(context).apply { backgroundKind = BackgroundKind.PICTURE; dimPercent = 0 }
        open().use { screen ->
            shows("four")
            val p = palette()
            eventually {
                val picture = screen.read { it.findViewById<ImageView>(R.id.thread_background) }
                assertEquals(View.VISIBLE, picture.visibility)
                assertNotNull(picture.drawable)
            }
            val cover = screen.read { colourOf(it.findViewById(R.id.thread_cover)) }
            assertEquals(View.VISIBLE, screen.read { it.findViewById<View>(R.id.thread_cover).visibility })
            // The picture is white: after the cover the text still reads on the worst pixel.
            val alpha = Color.alpha(cover) * 100 / 255
            assertTrue("cover $alpha", alpha >= Backgrounds.minimumCover(p) - 1)
            assertEquals(surface and 0xFFFFFF, cover and 0xFFFFFF)
        }
    }

    @Test
    fun aPictureThatIsNotThereIsTheSurface() {
        AppSettings(context).apply { backgroundKind = BackgroundKind.PICTURE }
        open().use { screen ->
            shows("four")
            assertFalse(BackgroundPicture.exists(context))
            assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.thread_background).visibility })
            assertEquals(surface, screen.read { colourOf(it.findViewById(R.id.thread_area)) })
        }
    }

    @Test
    fun olderMessagesCanBeLoadedWithAButton() {
        open().use { screen ->
            shows("four")
            val button = screen.read { it.findViewById<View>(R.id.load_older) }
            assertEquals(View.VISIBLE, button.visibility)
            assertTrue(button.isFocusable && button.isEnabled)
            val floor = context.resources.getDimension(R.dimen.touch_min)
            assertTrue("${button.height}", button.height >= floor - 1)
            onView(withId(R.id.load_older)).perform(click())
            shows("two")
            shows("one")
            // The next press asks the network; nothing more is there, and the button goes.
            eventually { onView(withId(R.id.load_older)).perform(click()) }
            eventually { assertEquals(1, fake.olderRequests) }
            shows("Beginning of history")
            eventually { assertEquals(View.GONE, screen.read { it.findViewById<View>(R.id.load_older).visibility }) }
        }
    }

    @Test
    fun theComposerStacksItsButtonsUnderTheBoxAtLargeTextAndNamesThemByTheirWords() {
        val before = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        try {
            open().use { screen ->
                shows("four")
                eventually {
                    val (box, send, row) = screen.read { Triple(it.findViewById<View>(R.id.text), it.findViewById<View>(R.id.send), it.findViewById<View>(R.id.composer_row)) }
                    assertTrue("one row at the normal size", send.top < box.bottom && box.width >= 120 * row.resources.displayMetrics.density)
                }
                assertEquals("Attach", screen.read { it.findViewById<TextView>(R.id.attach).text.toString() })
                assertEquals(null, screen.read { it.findViewById<View>(R.id.attach).contentDescription })
                assertEquals(null, screen.read { it.findViewById<View>(R.id.mic).contentDescription })
                assertEquals("Voice", screen.read { it.findViewById<TextView>(R.id.mic).text.toString() })
                assertEquals(2, screen.read { it.findViewById<TextView>(R.id.title).maxLines })
            }
            putSetting("system", "font_scale", "2.0")
            open().use { screen ->
                shows("four")
                eventually {
                    val (box, send, mic, row) = screen.read { listOf(it.findViewById<View>(R.id.text), it.findViewById<View>(R.id.send), it.findViewById<View>(R.id.mic), it.findViewById<View>(R.id.composer_row)) }
                    assertTrue("the box is the whole width: ${box.width} of ${row.width}", box.width >= row.width * 0.9)
                    fun top(v: View) = IntArray(2).also { v.getLocationInWindow(it) }[1]
                    assertTrue("the buttons are under the box", top(send) >= top(box) + box.height - 1 && top(mic) >= top(box) + box.height - 1)
                    assertTrue(send.right <= row.width + 1)
                }
            }
        } finally {
            putSetting("system", "font_scale", before.toString())
        }
    }

    @Test
    fun theComposerKeepsItsBoxAtTwoHundredPercentText() {
        val before = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        try {
            putSetting("system", "font_scale", "2.0")
            open().use { screen ->
                shows("four")
                eventually {
                    val box = screen.read { it.findViewById<View>(R.id.text) }
                    val send = screen.read { it.findViewById<View>(R.id.send) }
                    val width = screen.read { it.findViewById<View>(R.id.composer_row).width }
                    assertTrue("box ${box.width} of $width", box.width >= width / 4)
                    assertTrue(send.width > 0 && send.right <= width)
                    val scale = screen.read { it.resources.configuration.fontScale }
                    assertTrue("font scale $scale", scale >= 1.9f)
                }
                // Text grows with the scale: the send button's text is above the 12 sp floor at that scale.
                val floor = screen.read { android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, it.resources.displayMetrics) }
                assertTrue(screen.read { it.findViewById<TextView>(R.id.send).textSize } >= floor - 0.5f)
            }
        } finally {
            putSetting("system", "font_scale", before.toString())
        }
    }

    @Test
    fun theChipSaysInWordsWhichNetworkAReplyGoesTo() {
        val other = FakeSource().apply {
            addChat("f1", "Bob Example")
            addStored("f1", "f-m1", "running late", now - 300_000)
        }
        useFake(fake, other)
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
        fake.linkChats("messenger", "c1", "fake", "f1")
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(click())
            eventually { assertTrue(chipText().isNotEmpty() && chipText() != "No reply") }
            val first = chipText()
            eventually { assertEquals("Reply on $first", chipDescription()) }
            onView(withId(R.id.target)).perform(click())
            val second = listOf("Messenger", "Fake").first { it != first }
            onView(withText(second)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
            eventually { assertEquals("Reply on $second", chipDescription()) }
        }
    }

    private fun chipView(): TextView {
        var view: TextView? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull()
            view = resumed?.findViewById(R.id.target)
        }
        return view ?: error("no thread screen")
    }

    private fun chipText() = chipView().text.toString()
    private fun chipDescription() = chipView().contentDescription.toString()

    @Test
    fun theComposerButtonsHaveTheirVisibleWordInTheirSpokenName() {
        open().use { screen ->
            shows("four")
            for (id in listOf(R.id.attach, R.id.mic)) {
                val view = screen.read { it.findViewById<TextView>(id) }
                assertTrue("${view.text} in ${view.contentDescription}", (view.contentDescription ?: view.text).toString().contains(view.text.toString(), ignoreCase = true))
                assertTrue(view.height >= context.resources.getDimension(R.dimen.touch_min) - 1)
            }
        }
    }
}
