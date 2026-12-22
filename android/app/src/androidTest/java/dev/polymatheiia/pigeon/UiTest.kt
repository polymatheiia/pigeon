package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Every Kotlin-built or platform-drawn control is on the owner's palette, not on the default blue. */
class UiTest {
    @get:Rule val permission = notifications()

    private val teal = 0xFF0F766E.toInt()
    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example"); add("c1", "m1", "hi", 1000) }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** The colour a filled button is drawn with when enabled. */
    private fun fillOf(button: Button): Int {
        val ripple = button.background as RippleDrawable
        val layer = ripple.getDrawable(0)
        if (layer is GradientDrawable) return layer.color!!.defaultColor
        val states = layer as android.graphics.drawable.StateListDrawable
        states.state = intArrayOf(android.R.attr.state_enabled)
        return ((states.current) as GradientDrawable).color!!.defaultColor
    }

    fun views(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    @Test
    fun aFilledButtonIsOnTheChosenAccentNotTheDefaultOne() {
        AppSettings(context).accent = teal
        val p = LookChoices.resolved(AppSettings(context), night)
        assertNotEquals(PaletteGenerator.DEFAULT_ACCENT, p.accent)
        launch<ChatListActivity>().use { screen ->
            screen.onActivity { activity ->
                val primary = activity.findViewById<Button>(R.id.new_chat)
                assertEquals("button new chat", p.accent, fillOf(primary))
                assertEquals(p.onAccent, primary.textColors.getColorForState(intArrayOf(android.R.attr.state_enabled), 0))
                // The menu's lines and its ⋮ read on the surface, not on the accent.
                for (id in listOf(R.id.backup_open, R.id.suggestions)) {
                    assertEquals("button $id", p.onSurface, activity.findViewById<Button>(id).textColors.getColorForState(intArrayOf(android.R.attr.state_enabled), 0))
                }
                assertEquals(p.onSurface, activity.findViewById<android.widget.ImageButton>(R.id.more_open).imageTintList!!.defaultColor)
            }
        }
    }

    @Test
    fun theChatListHasOneFilledActionAndEveryOtherButtonOfItsHeaderIsTonal() {
        launch<ChatListActivity>().use { screen ->
            screen.onActivity { activity ->
                // New chat floats over the list; the header's prompts are tonal and none of them is filled.
                val header = activity.findViewById<View>(R.id.header_scroll)
                val kinds = views(header).filterIsInstance<Button>().filter { it.parent !== activity.findViewById<View>(R.id.filters) }
                    .map { (it.id) to activity.look.kindOf(it) }
                assertEquals("no filled button in the header: $kinds", emptyList<Int>(), kinds.filter { it.second == Look.Kind.FILLED }.map { it.first })
                assertTrue(kinds.any { it.second == Look.Kind.TONAL })
                assertEquals(LookChoices.resolved(AppSettings(context), night).accent, fillOf(activity.findViewById(R.id.new_chat)))
            }
        }
    }

    @Test
    fun aRowWithoutAPictureShowsTheInitialInTheRoomForOneSoTheNameDoesNotMoveWhenItArrives() {
        launch<ChatListActivity>().use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val pictures = views(activity.findViewById<View>(R.id.chats)).filter { it.id == R.id.picture }
                    assertTrue("a row is shown", pictures.isNotEmpty())
                    for (picture in pictures) {
                        assertEquals(View.VISIBLE, picture.visibility)
                        val name = (picture.parent as View).findViewById<TextView>(R.id.name).text.toString()
                        assertEquals(initialOf(name), ((picture as android.widget.ImageView).drawable as? InitialDrawable)?.letter)
                        assertEquals(activity.resources.getDimensionPixelSize(R.dimen.avatar_size), picture.width)
                    }
                }
            }
        }
    }

    @Test
    fun theChipsAreLeftToTheListToPaint() {
        AppSettings(context).accent = teal
        launch<ChatListActivity>().use { screen ->
            screen.onActivity { activity ->
                assertTrue(activity.look.kindOf(activity.findViewById(R.id.filter_all)) == Look.Kind.KEEP)
            }
        }
    }

    @Test
    fun aDialogIsOnTheSurfaceAndItsButtonsOnTheAccent() {
        AppSettings(context).accent = teal
        val p = LookChoices.resolved(AppSettings(context), night)
        launch<NewChatActivity>().use { screen ->
            var dialog: AlertDialog? = null
            screen.onActivity { activity ->
                dialog = AlertDialog.Builder(activity).setTitle("Title").setMessage("Message")
                    .setPositiveButton("Yes", null).setNegativeButton("No", null).showThemed()
            }
            eventually {
                val d = dialog!!
                val window = d.window!!.decorView
                assertEquals(p.surfaceContainerHigh, (d.window!!.decorView.background as GradientDrawable).color!!.defaultColor)
                for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
                    val colour = d.getButton(which).textColors.defaultColor
                    assertEquals(Ui.textOn(p, p.surfaceContainerHigh), colour)
                    assertTrue(PaletteGenerator.contrast(colour, p.surfaceContainerHigh) >= PaletteGenerator.TEXT)
                    assertTrue(d.getButton(which).height >= window.resources.getDimensionPixelSize(R.dimen.touch_min) - 1)
                }
                val message = d.findViewById<TextView>(android.R.id.message)
                assertEquals(p.onSurface, message.currentTextColor)
            }
            screen.onActivity { dialog?.dismiss() }
        }
    }

    @Test
    fun aDialogIsDismissedWhenItsScreenGoesAway() {
        val scenario = launch<NewChatActivity>()
        var dialog: AlertDialog? = null
        scenario.onActivity { activity ->
            dialog = AlertDialog.Builder(activity).setTitle("Open").setItems(arrayOf("a", "b"), null).showThemed()
        }
        eventually { assertTrue(dialog!!.isShowing) }
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
        eventually { assertTrue("the dialog was left on a dead window", !dialog!!.isShowing) }
    }

    @Test
    fun theRowsOfALongDialogListAreOnThePaletteAlsoWhenTheyAreMadeByScrolling() {
        AppSettings(context).accent = teal
        AppSettings(context).theme = ThemeChoice.DARK
        val p = LookChoices.resolved(AppSettings(context), true)
        launch<NewChatActivity>().use { screen ->
            var dialog: AlertDialog? = null
            screen.onActivity { activity ->
                dialog = AlertDialog.Builder(activity).setTitle("Many").setItems(Array(80) { "item $it" }, null).showThemed()
            }
            eventually { assertTrue(dialog!!.listView.childCount > 0) }
            screen.onActivity { dialog!!.listView.setSelection(79) }
            eventually {
                val list = dialog!!.listView
                val last = (0 until list.childCount).map { list.getChildAt(it) }.filterIsInstance<TextView>().last()
                assertEquals("item 79", last.text.toString())
                for (i in 0 until list.childCount) assertEquals(p.onSurface, (list.getChildAt(i) as TextView).currentTextColor)
            }
            screen.onActivity { dialog?.dismiss() }
        }
    }

    @Test
    fun textButtonsReadOnAnySurfaceAtTheExtremesOfAccent() {
        val accents = ACCENT_PRESETS.map { it.second } + listOf<Int>(0xFF808080.toInt(), 0xFFFFFF00.toInt(), 0xFF00FFFF.toInt(), 0xFFFF00FF.toInt(), 0xFF123456.toInt(), 0xFFEEEEAA.toInt(), 0xFF010203.toInt())
        var checked = 0
        for (accent in accents) {
            val ok = LookChoices.checkAccent(accent) as? AccentCheck.Ok ?: continue
            for (p in listOf(ok.light, ok.dark)) {
                checked++
                for (ground in listOf(p.surface, p.surfaceContainerLow, p.surfaceContainer, p.surfaceContainerHigh, p.bubbleIn, p.bubbleOut)) {
                    val colour = Ui.textOn(p, ground)
                    assertTrue("accent ${colourText(accent)} on ${colourText(ground)}", PaletteGenerator.contrast(colour, ground) >= PaletteGenerator.TEXT)
                }
                assertTrue(PaletteGenerator.contrast(p.onAccent, p.accent) >= PaletteGenerator.TEXT)
            }
        }
        assertTrue(checked >= 10)
    }

    @Test
    fun theButtonsInABubbleReadOnTheBubble() {
        AppSettings(context).accent = 0xFFB45309.toInt()
        val p = LookChoices.resolved(AppSettings(context), night)
        useFake(FakeEngineApi().apply {
            addChat("c1", "Bob Example")
            add("c1", "m1", "hello", 1000)
        })
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use { screen ->
            shows("hello")
            screen.onActivity { activity ->
                var seen = 0
                for (row in views(activity.window.decorView).filter { it.id == R.id.bubble }) {
                    val ground = (row.background as GradientDrawable).color!!.defaultColor
                    for (b in views(row).filterIsInstance<Button>()) {
                        seen++
                        val colour = b.textColors.getColorForState(intArrayOf(android.R.attr.state_enabled), 0)
                        assertTrue("${b.text} ${colourText(colour)} on ${colourText(ground)} kind ${activity.look.kindOf(b)} acc ${colourText(p.accent)}", PaletteGenerator.contrast(colour, ground) >= PaletteGenerator.TEXT)
                    }
                }
                assertTrue("a bubble with media buttons exists", seen > 0)
            }
        }
    }

    @Test
    fun aScreenThatPaintsItsOwnButtonsKeepsThem() {
        fake.createFolder("Work", "", FolderRules())
        fake.createFolder("Family", "", FolderRules())
        launch<FolderEditorActivity>().use { screen ->
            shows("Work")
            screen.onActivity { activity ->
                val p = LookChoices.resolved(AppSettings(context), night)
                val buttons = views(activity.window.decorView).filterIsInstance<Button>()
                val move = buttons.first { it.contentDescription?.toString()?.startsWith("Move") == true }
                assertEquals(Look.Kind.KEEP, activity.look.kindOf(move))
                assertEquals(p.surface, (move.background as GradientDrawable).color!!.defaultColor)
                assertEquals(p.accent, (activity.findViewById<Button>(R.id.folder_new).background as GradientDrawable).color!!.defaultColor)
            }
        }
    }
}
