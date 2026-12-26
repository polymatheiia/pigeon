package dev.polymatheiia.pigeon

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewInteraction
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule

val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

/** Without it the permission dialog covers the screens. */
fun notifications(): GrantPermissionRule =
    GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

/** Puts the fake behind the screens, with any other networks beside Messenger. */
fun useFake(fake: FakeEngineApi, vararg others: FakeSource) {
    Engine.reset()
    Engine.open = { _, listener -> fake.also { it.listener = listener } }
    Engine.extraSources = others.map { other -> { emit -> other.also { it.emit = emit } } }
}

/** What the accounts of these kinds, or of every kind when none is named, left on this device: a fresh install again. */
fun wipeAccounts(vararg kinds: NetworkKind) {
    for (slot in kinds.ifEmpty { NetworkKind.entries.toTypedArray() }.flatMap(Accounts::slots)) {
        Accounts.dir(context, slot).deleteRecursively()
        java.io.File(context.filesDir, "$slot.gone").deleteRecursively()
        java.io.File(context.filesDir, "$slot.key").delete()
    }
    Accounts.reset()
}

/**
 * Puts fakes behind the screens, as on a phone: Messenger's as the session's own, and each of [accounts] marked as added
 * and opened by its kind's factory.
 */
fun useAccounts(messenger: FakeEngineApi, vararg accounts: Pair<String, FakeEngineApi>) {
    Engine.reset()
    Engine.open = { _, listener -> messenger.also { it.listener = listener } }
    accounts.forEach { (slot, _) -> Accounts.mark(context, slot) }
    val fakes = accounts.toMap()
    useFactories(fakes::getValue)
}

/** Every account with an engine is made on the fake of its slot, which tags its events with it as the engine does. */
fun useFactories(fake: (String) -> FakeEngineApi) {
    fun make(source: (String, FakeEngineApi) -> Source): (Context, String) -> (((SourceEvent) -> Unit) -> Source) = { _, slot ->
        { emit ->
            val api = fake(slot)
            api.listener = engineListener(emit)
            api.network = slot
            source(slot, api)
        }
    }
    Engine.factories[NetworkKind.MESSENGER] = make { slot, api -> EngineSource.messenger(api, slot) }
    Engine.factories[NetworkKind.WHATSAPP] = make { slot, api -> whatsAppSource(slot, api) }
    Engine.factories[NetworkKind.INSTAGRAM] = make { slot, api -> instagramSource(api, slot) }
    Engine.factories[NetworkKind.SIGNAL] = make { slot, api -> signalSource(api, slot) }
}

/**
 * A barrier instead of a sleep: returns when everything the engine's two work queues were given before this call has run
 * and its answers have been handled on the main thread. It does not wait for work on threads of its own (a share's copy,
 * a recorder); a test of those keeps a bounded wait for the thing it expects.
 */
fun engineIdle() {
    repeat(2) {
        val read = java.util.concurrent.CountDownLatch(1)
        val call = java.util.concurrent.CountDownLatch(1)
        Engine.read(context, {}) { read.countDown() }
        Engine.call(context, {}) { call.countDown() }
        check(read.await(10, java.util.concurrent.TimeUnit.SECONDS) && call.await(10, java.util.concurrent.TimeUnit.SECONDS)) { "the engine did not go idle" }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }
}

/** Opens the session, for a test that uses it without a screen. */
fun openEngine() {
    val opened = java.util.concurrent.CountDownLatch(1)
    Engine.read(context, {}) { opened.countDown() }
    check(opened.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "the engine did not open" }
}

/**
 * Runs a shell command and waits until it has finished. A command that is only started and then closed may still be
 * running when the next test begins: a font size or animation scale put back late is what the next test runs under.
 */
fun shell(command: String): String {
    val output = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes().toString(Charsets.UTF_8) }
}

/** Puts a system setting until it stays: of two font sizes put shortly after each other, Android 17 writes the first one back. */
fun keepSetting(namespace: String, key: String, value: String) = eventually {
    shell("settings put $namespace $key $value")
    val now = shell("settings get $namespace $key").trim()
    check(now.toFloatOrNull() == value.toFloatOrNull()) { "$key is $now, not $value yet" }
}

/** Puts a system setting and waits until it reads back, and, for the font size, until this app's resources show it. */
fun putSetting(namespace: String, key: String, value: String) {
    keepSetting(namespace, key, value)
    if (key == "font_scale") eventually { check(Math.abs(context.resources.configuration.fontScale - value.toFloat()) < 0.01f) { "the font scale is not $value yet" } }
}

/** Retries until it passes: the screens load on background threads. */
fun <T> eventually(check: () -> T): T {
    val deadline = SystemClock.elapsedRealtime() + 15000
    while (true) {
        try {
            return check()
        } catch (e: Throwable) {
            if (SystemClock.elapsedRealtime() > deadline) throw e
            SystemClock.sleep(50)
        }
    }
}

fun shows(text: String): ViewInteraction = eventually { onView(withText(text)).check(matches(isDisplayed())) }

/** A shown view read out as [text]: the chat row says its network and marks this way, not as visible words. */
fun described(text: String): ViewInteraction =
    eventually { onView(androidx.test.espresso.matcher.ViewMatchers.withContentDescription(text)).check(matches(isDisplayed())) }

/** Opens Settings from the chat list: the networks and the actions used now and then live there. */
fun openMenu() {
    eventually { onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.settings_open)).check(matches(isDisplayed())) }
        .perform(androidx.test.espresso.action.ViewActions.click())
}

inline fun <reified A : android.app.Activity> launch(): ActivityScenario<A> = ActivityScenario.launch(A::class.java)

/** A connection to the socket a computer sends the login to. */
fun connectLogin(code: String) = LocalSocket().apply {
    try {
        connect(LocalSocketAddress("um-login-$code"))
    } catch (e: java.io.IOException) {
        close()
        throw e
    }
}

/** Sends one line there and returns what it answers, up to its end. A reset counts as the end. */
fun sendLogin(code: String, line: String): String = connectLogin(code).use { socket ->
    socket.soTimeout = 15_000
    runCatching { socket.outputStream.write("$line\n".toByteArray()) }
    val reply = java.io.ByteArrayOutputStream()
    runCatching { socket.inputStream.copyTo(reply) }
    reply.toString()
}

/** A web server on this device that keeps what each request's headers said. */
class LocalServer(
    replyHeaders: List<String> = emptyList(),
    private val body: String = "ok",
    /** The extra headers for a path; may take its time. */
    private val headersFor: (String) -> List<String> = { replyHeaders },
) : AutoCloseable {
    private val socket = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))

    /** Header names are lower case. "path" is the requested path. */
    val requests = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()

    init {
        kotlin.concurrent.thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) { runCatching { client.use(::answer) } }
            }
        }
    }

    private fun answer(client: java.net.Socket) {
        val input = client.getInputStream().bufferedReader()
        val first = input.readLine() ?: return
        val headers = mutableMapOf("path" to first.split(" ")[1])
        while (true) {
            val line = input.readLine()
            if (line.isNullOrEmpty()) break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        requests.add(headers)
        val extra = headersFor(headers.getValue("path")).joinToString("") { "$it\r\n" }
        client.getOutputStream().write(
            ("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.toByteArray().size}\r\n" +
                "Connection: close\r\n$extra\r\n$body").toByteArray(),
        )
    }

    fun url(path: String) = "http://127.0.0.1:${socket.localPort}$path"

    override fun close() = socket.close()
}

/**
 * A barrier for the Telegram fakes, in place of a sleep: returns when the fake TDLib's queue, the session's thread and the
 * source's two work threads have run everything given them before the call, and what that gave each other in turn.
 */
fun settle(td: FakeTd, source: TelegramSource) {
    repeat(2) {
        td.idle()
        source.idle()
    }
}

/** What a file the app keeps says, sealed or not. */
fun contentOf(path: String): ByteArray = Vault.open(context, java.io.File(path)).stream().use { it.readBytes() }

/** The owner's choice of sender, text and reply in notifications; without it they name only the network. */
fun showTextInNotifications() {
    AppSettings(context).lockedNotificationText = true
}

/** The address behind a notification's tag, which to anyone else says nothing. */
fun addressOfTag(tag: String?): String = notificationAddress(context, tag)?.toString() ?: tag.orEmpty()

/** Scrolls the screen so the view is in the middle: Espresso's own scrollTo gives up on a long page, as Settings is. */
fun reveal() = object : androidx.test.espresso.ViewAction {
    override fun getConstraints(): org.hamcrest.Matcher<android.view.View> = androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA(
        androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(android.widget.ScrollView::class.java),
    )
    override fun getDescription() = "scroll into view"
    override fun perform(ui: androidx.test.espresso.UiController, view: android.view.View) {
        var top = 0
        var node: android.view.View = view
        while (node.parent !is android.widget.ScrollView) {
            top += node.top
            node = node.parent as android.view.View
        }
        top += node.top
        val scroll = node.parent as android.widget.ScrollView
        scroll.scrollTo(0, maxOf(0, top - scroll.height / 2))
        ui.loopMainThreadUntilIdle()
    }
}
