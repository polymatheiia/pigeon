package dev.quemachine.unifiedmessenger

import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import org.junit.Rule
import org.junit.Test
import java.io.File

class LogTest {
    @get:Rule val permission = notifications()

    @Test
    fun showsTheEndOfTheEngineLog() {
        useFake(FakeEngineApi())
        val log = File(Engine.dataDir(context), "engine.log")
        log.parentFile!!.mkdirs()
        log.writeText("first line\n" + "x".repeat(300_000) + "\nthe last line\n")
        try {
            launch<LogActivity>().use {
                eventually { onView(withId(R.id.log_text)).check(matches(withSubstring("the last line"))) }
            }
        } finally {
            log.delete()
        }
    }
}
