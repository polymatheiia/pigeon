package dev.polymatheiia.pigeon

import android.app.LocaleManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.LocaleList
import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The app is declared right-to-left capable, and the thread mirrors under an RTL language. */
class RtlTest {
    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "from bob", now - 600_000)
        add("c1", "m2", "mine", now - 500_000, fromMe = true, status = "sent")
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        AppSettings(context).clear()
        Engine.reset()
    }

    @Test
    fun theManifestDeclaresRtlAnIconAndOnlyTheDoorsThatAreNeeded() {
        assertTrue(context.applicationInfo.flags and ApplicationInfo.FLAG_SUPPORTS_RTL != 0)
        assertTrue("an application icon", context.applicationInfo.icon != 0)
        val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val doors = context.packageManager.queryIntentActivities(launcher, PackageManager.MATCH_DISABLED_COMPONENTS).map { it.activityInfo.name }
        assertEquals("one launcher entry", listOf(ChatListActivity::class.java.name), doors)
    }

    @Test
    fun underAnRtlLanguageTheirBubblesSitAtTheRightAndMineAtTheLeft() {
        context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("ar")
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use { screen ->
            eventually {
                screen.onActivity { activity ->
                    val list = activity.findViewById<ListView>(R.id.messages)
                    assertEquals(View.LAYOUT_DIRECTION_RTL, list.layoutDirection)
                    fun row(body: String) = (0 until list.childCount).map { list.getChildAt(it) }.first { it.findViewById<TextView>(R.id.body)?.text == body }
                    val width = list.width
                    val theirs = row("from bob").findViewById<View>(R.id.bubble)
                    val mine = row("mine").findViewById<View>(R.id.bubble)
                    val theirsRight = IntArray(2).also { theirs.getLocationInWindow(it) }[0] + theirs.width
                    val mineLeft = IntArray(2).also { mine.getLocationInWindow(it) }[0]
                    assertTrue("theirs at the right: ends at $theirsRight of $width", theirsRight > width * 0.9)
                    assertTrue("mine at the left: starts at $mineLeft", mineLeft < width * 0.1)
                }
            }
        }
    }
}
