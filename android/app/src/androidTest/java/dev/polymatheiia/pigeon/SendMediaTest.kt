package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters

// In name order, so that the first request for the microphone comes before the tests that grant it.
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SendMediaTest {
    @get:Rule val permission = notifications()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val engine = FakeEngineApi()
    private val source = FakeSource().apply { addChat("c1", "Carol Example") }
    private val key = ChatKey("fake", "c1")
    private val made = mutableListOf<File>()
    private val monitors = mutableListOf<Instrumentation.ActivityMonitor>()

    @After
    fun cleanUp() {
        monitors.forEach { instrumentation.removeMonitor(it) }
        made.forEach { it.delete() }
        captures().forEach { it.delete() }
    }

    private fun open(): ActivityScenario<ThreadActivity> {
        useFake(engine, source)
        return ActivityScenario.launch(ThreadActivity.intent(context, key, "Carol Example"))
    }

    /** What is waiting in the capture directory, where copies of what is being sent are kept. */
    private fun captures(): List<File> =
        File(context.filesDir, "engine/media/capture").listFiles().orEmpty().toList()

    /** A file that the provider hands out under a name, as a picker would. */
    private fun picked(name: String, bytes: ByteArray): Uri {
        val dir = File(context.filesDir, "engine/media").apply { mkdirs() }
        val file = File(dir, "in-${made.size}-${System.nanoTime()}").also { it.writeBytes(bytes); made += it }
        return VaultProvider.uri(context, file, name, "")
    }

    private fun jpeg(width: Int, height: Int, orientation: Int): ByteArray {
        // Top left quarter red, the rest blue.
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        for (y in 0 until height / 2) for (x in 0 until width / 2) bitmap.setPixel(x, y, Color.RED)
        val file = File.createTempFile("src", ".jpg", context.cacheDir).also { made += it }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        return file.readBytes()
    }

    /** Answers a picker that is started with this result. Only calls to startActivity are looked at: the screen itself still opens. */
    private fun picker(vararg actions: String, result: Instrumentation.ActivityResult): Instrumentation.ActivityMonitor =
        answering(*actions) { result }

    private fun answering(vararg actions: String, answer: (Intent) -> Instrumentation.ActivityResult): Instrumentation.ActivityMonitor {
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action in actions) answer(intent) else null
        }
        instrumentation.addMonitor(monitor)
        monitors += monitor
        return monitor
    }

    private val gallery = arrayOf(MediaStore.ACTION_PICK_IMAGES, Intent.ACTION_OPEN_DOCUMENT)
    private val files = arrayOf(Intent.ACTION_OPEN_DOCUMENT)

    private fun chosen(uri: Uri) = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))

    private fun attach(choice: String) {
        onView(withId(R.id.attach)).perform(click())
        onView(withText(choice)).perform(click())
    }

    private fun shownError(scenario: ActivityScenario<ThreadActivity>): String {
        var text = ""
        scenario.onActivity { text = it.findViewById<TextView>(R.id.error).run { if (visibility == android.view.View.VISIBLE) this.text.toString() else "" } }
        return text
    }

    private fun settles() = SystemClock.sleep(700)

    private fun allowMicrophone() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.RECORD_AUDIO)
    }

    // The permission dialog belongs to another app: its window is read through accessibility.
    private fun dialogButton(vararg ids: String): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        return ids.firstNotNullOfOrNull { root.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/$it").firstOrNull() }
    }

    @Test
    fun photoIsCompressed() {
        val uri = picked("big.jpg", jpeg(4000, 3000, ExifInterface.ORIENTATION_ROTATE_90))
        val prepared = prepare(context, uri, asFile = false)
        made += File(prepared.path)

        assertEquals(MediaKind.PHOTO, prepared.kind)
        assertEquals("image/jpeg", prepared.mime)
        assertEquals("big.jpg", prepared.name)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        assertTrue(prepared.path, prepared.path.endsWith(Vault.SUFFIX))
        val bytes = contentOf(prepared.path)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals("JPEG", "image/jpeg", bounds.outMimeType)
        // The picture is 4000 wide and 3000 high, turned upright by its orientation: 3000 wide, 4000 high.
        assertEquals(2048, maxOf(bounds.outWidth, bounds.outHeight))
        assertEquals(1536, bounds.outWidth)
        assertEquals(2048, bounds.outHeight)
        assertEquals(1536, prepared.width)
        assertEquals(2048, prepared.height)
        // Turned for good: the file itself no longer says that it is turned.
        val orientation = ExifInterface(bytes.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        assertNotEquals(ExifInterface.ORIENTATION_ROTATE_90, orientation)
        // The red top left corner is at the top right after a turn to the right.
        val picture = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val topRight = picture.getPixel(picture.width * 9 / 10, picture.height / 10)
        val topLeft = picture.getPixel(picture.width / 10, picture.height / 10)
        assertTrue("top right is red", Color.red(topRight) > 150 && Color.blue(topRight) < 100)
        assertTrue("top left is blue", Color.blue(topLeft) > 150 && Color.red(topLeft) < 100)
        // Nothing but the picture to send is left.
        assertEquals(listOf(prepared.path), captures().map { it.path })
    }

    @Test
    fun pictureOfUnknownTypeIsStillAPhoto() {
        // No extension and no type from the provider, as for a camera's file.
        val prepared = prepare(context, picked("IMG", jpeg(300, 200, ExifInterface.ORIENTATION_NORMAL)), asFile = false)
        made += File(prepared.path)
        assertEquals(MediaKind.PHOTO, prepared.kind)
        assertEquals("image/jpeg", prepared.mime)
        assertEquals("IMG.jpg", prepared.name)
    }

    @Test
    fun galleryPhotoIsSentAsPhoto() {
        picker(*gallery, result = chosen(picked("IMG 1.jpg", jpeg(300, 200, ExifInterface.ORIENTATION_NORMAL))))
        var sentSize = 0L
        source.whileSending = { sentSize = contentOf(source.sentFiles.single().path).size.toLong() }
        open().use {
            attach("Photo or video")
            eventually { assertEquals(1, source.sentFiles.size) }
        }
        val sent = source.sentFiles.single()
        assertEquals("c1", sent.chatID)
        assertEquals(MediaKind.PHOTO, sent.kind)
        assertEquals("image/jpeg", sent.mime)
        assertEquals(300, sent.width)
        assertEquals(200, sent.height)
        assertTrue(sentSize > 0)
        // The copies are gone once the call has returned.
        eventually { assertEquals(emptyList<File>(), captures()) }
    }

    @Test
    fun sendAsFileKeepsBytes() {
        // Not a picture the decoder could read: it must not be looked at.
        val bytes = ByteArray(5000) { (it * 31).toByte() }
        picker(*files, result = chosen(picked("scan ../final.jpg", bytes)))
        var seen = ByteArray(0)
        source.whileSending = { seen = contentOf(source.sentFiles.single().path) }
        open().use {
            attach("File")
            eventually { assertEquals(1, source.sentFiles.size) }
        }
        val sent = source.sentFiles.single()
        assertEquals(MediaKind.FILE, sent.kind)
        assertEquals("image/jpeg", sent.mime)
        // A label only: no separator, and never a path.
        assertEquals("scan .._final.jpg", sent.name)
        assertFalse(sent.name.contains('/'))
        assertEquals(0, sent.width)
        assertTrue(bytes.contentEquals(seen))
        eventually { assertEquals(emptyList<File>(), captures()) }
        assertTrue(sent.path, sent.path.endsWith(Vault.SUFFIX))
        // The copy is not where the name says.
        assertFalse(sent.path.contains("final"))
    }

    @Test
    fun emptyUriThrows() {
        val empty = picked("empty.pdf", ByteArray(0))
        val error = runCatching { prepare(context, empty, asFile = true) }.exceptionOrNull()
        assertEquals("This file is empty", error?.message)
        val gone = picked("gone.pdf", byteArrayOf(1)).also { made.last().delete() }
        assertEquals("This file cannot be read", runCatching { prepare(context, gone, asFile = true) }.exceptionOrNull()?.message)
        assertEquals("This file cannot be read", runCatching { prepare(context, Uri.parse("file:///etc/hostname"), asFile = true) }.exceptionOrNull()?.message)
        assertEquals(emptyList<File>(), captures())

        // On screen: the message, and nothing sent.
        picker(*files, result = chosen(empty))
        open().use { scenario ->
            attach("File")
            shows("This file is empty")
            settles()
            assertEquals(0, source.sentFiles.size)
            assertTrue(shownError(scenario).isNotEmpty())
        }
        assertEquals(emptyList<File>(), captures())
    }

    @Test
    fun oversizeShowsMessage() {
        source.maxFileBytes = 1000
        picker(*files, result = chosen(picked("big.zip", ByteArray(2000) { 7 })))
        open().use { scenario ->
            attach("File")
            eventually { assertTrue(shownError(scenario).startsWith("This file is too large")) }
            settles()
            assertEquals(0, source.sentFiles.size)
            // The screen is usable again.
            scenario.onActivity {
                assertTrue(it.findViewById<android.view.View>(R.id.attach).isEnabled)
                assertTrue(it.findViewById<android.view.View>(R.id.mic).isEnabled)
            }
        }
        assertEquals(emptyList<File>(), captures())
    }

    @Test
    fun theEnginesOwnLimitIsShownAndNothingIsRetried() {
        source.sendError = "The file is over 25 MB"
        picker(*files, result = chosen(picked("a.zip", ByteArray(100) { 7 })))
        open().use { scenario ->
            attach("File")
            shows("The file is over 25 MB")
            settles()
            assertEquals(1, source.sentFiles.size)
            assertEquals(0, source.retried.size)
            scenario.onActivity { assertTrue(it.findViewById<android.view.View>(R.id.attach).isEnabled) }
        }
        eventually { assertEquals(emptyList<File>(), captures()) }
    }

    @Test
    fun doubleTapSendsOnce() {
        val uri = picked("a.pdf", ByteArray(100) { 7 })
        source.sendGate = CountDownLatch(1)
        open().use { scenario ->
            // Both taps arrive before the main thread has drawn anything.
            scenario.onActivity {
                it.sendUri(uri, asFile = true)
                it.sendUri(uri, asFile = true)
                // Disabled at once, and not only after the first call has come back.
                assertFalse(it.findViewById<android.view.View>(R.id.attach).isEnabled)
                assertFalse(it.findViewById<android.view.View>(R.id.mic).isEnabled)
            }
            eventually { assertEquals(1, source.sentFiles.size) }
            settles()
            assertEquals(1, source.sentFiles.size)
            source.sendGate!!.countDown()
            eventually {
                scenario.onActivity { assertTrue(it.findViewById<android.view.View>(R.id.attach).isEnabled) }
            }
            settles()
            assertEquals(1, source.sentFiles.size)
        }
    }

    @Test
    fun cancelledPickerSendsNothing() {
        open().use { scenario ->
            for (result in listOf(
                Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
                Instrumentation.ActivityResult(Activity.RESULT_OK, null),
                Instrumentation.ActivityResult(Activity.RESULT_OK, Intent()),
            )) {
                monitors.forEach { instrumentation.removeMonitor(it) }
                picker(*files, *gallery, result = result)
                attach("File")
                settles()
                attach("Photo or video")
                settles()
                scenario.onActivity { assertTrue(it.findViewById<android.view.View>(R.id.attach).isEnabled) }
            }
            // The camera is the same: nothing was taken.
            monitors.forEach { instrumentation.removeMonitor(it) }
            picker(MediaStore.ACTION_IMAGE_CAPTURE, result = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null))
            attach("Camera")
            settles()
            assertEquals("", shownError(scenario))
        }
        assertEquals(0, source.sentFiles.size)
        assertEquals(emptyList<File>(), captures())
    }

    @Test
    fun cameraPictureIsSentAndNoCameraPermissionIsAsked() {
        var output: Uri? = null
        answering(MediaStore.ACTION_IMAGE_CAPTURE) { intent ->
            // What the camera app does: it writes the picture where it was told to.
            @Suppress("DEPRECATION")
            output = intent.getParcelableExtra(android.provider.MediaStore.EXTRA_OUTPUT)
            context.contentResolver.openOutputStream(output!!, "w")!!.use { it.write(jpeg(640, 480, ExifInterface.ORIENTATION_NORMAL)) }
            Instrumentation.ActivityResult(Activity.RESULT_OK, null)
        }
        // The camera writes a plain file. It is gone before anything is sent, however long that takes.
        var waiting = emptyList<String>()
        source.whileSending = { waiting = captures().map { it.name } }
        open().use {
            attach("Camera")
            eventually { assertEquals(1, source.sentFiles.size) }
            eventually { assertEquals(1, waiting.size) }
        }
        assertTrue("$waiting", waiting.single().endsWith(Vault.SUFFIX))
        val sent = source.sentFiles.single()
        assertEquals(MediaKind.PHOTO, sent.kind)
        assertEquals(640, sent.width)
        assertTrue(output!!.toString().startsWith("content://${context.packageName}.media/"))
        eventually { assertEquals(emptyList<File>(), captures()) }
        val requested = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toList()
        assertFalse(requested.contains(android.Manifest.permission.CAMERA))
    }

    @Test
    fun leftoversAreRemovedWhenTheScreenOpens() {
        val stale = File(context.filesDir, "engine/media/capture").apply { mkdirs() }.resolve("stale").also { it.writeBytes(byteArrayOf(1)) }
        open().use { eventually { assertFalse(stale.exists()) } }
    }

    @Test
    fun aCopyThatIsBeingWrittenSurvivesAScreenThatOpens() {
        val target = Captures.create(context)
        try {
            Vault.write(context, target) {
                it.write(ByteArray(200_000))
                Captures.sweep(context)
                it.write(1)
            }
            assertEquals(200_001, contentOf(target.path).size)
        } finally {
            Captures.drop(target)
        }
        // What a killed run left half written goes.
        val left = File(Captures.dir(context), "123.tmp").apply { writeText("half") }
        Captures.sweep(context)
        assertFalse(left.exists())
    }

    @Test
    fun voiceRecordingIsAudioMp4() {
        allowMicrophone()
        var head = ByteArray(0)
        source.whileSending = { head = contentOf(source.sentFiles.single().path).copyOf(12) }
        open().use { scenario ->
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            SystemClock.sleep(1800)
            // What is being recorded has no name in the directory: it cannot be left behind.
            assertEquals(emptyList<File>(), captures())
            // Two taps in one frame.
            scenario.onActivity {
                val stop = it.findViewById<android.view.View>(R.id.record_stop)
                stop.performClick()
                stop.performClick()
            }
            eventually { assertEquals(1, source.sentFiles.size) }
            settles()
            assertEquals(1, source.sentFiles.size)
            scenario.onActivity { assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.recording_box).visibility) }
        }
        val sent = source.sentFiles.single()
        assertEquals(MediaKind.VOICE, sent.kind)
        assertEquals("audio/mp4", sent.mime)
        assertTrue(sent.path, sent.path.endsWith(Vault.SUFFIX))
        assertTrue("${sent.durationMS} ms", sent.durationMS in 1000..6000)
        // An MP4 file: "ftyp" follows its first length.
        assertEquals("ftyp", String(head, 4, 4, Charsets.ISO_8859_1))
        eventually { assertEquals(emptyList<File>(), captures()) }
    }

    @Test
    fun shortRecordingAndCancelledRecordingSendNothing() {
        allowMicrophone()
        open().use { scenario ->
            // Started and stopped within the same moment: well under a second.
            scenario.onActivity {
                it.findViewById<android.view.View>(R.id.mic).performClick()
                it.findViewById<android.view.View>(R.id.record_stop).performClick()
            }
            shows("Recording too short")
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            SystemClock.sleep(1500)
            onView(withId(R.id.record_cancel)).perform(click())
            eventually { scenario.onActivity { assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.recording_box).visibility) } }
            // Leaving the screen discards a recording too: the microphone is not kept.
            onView(withId(R.id.mic)).perform(click())
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            scenario.onActivity { assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.recording_box).visibility) }
        }
        settles()
        assertEquals(0, source.sentFiles.size)
        assertEquals(emptyList<File>(), captures())
    }

    /**
     * The first tap asks, the screen does not ask by itself, and a denial starts nothing. Revoking a
     * permission kills the process that holds it, this one included: so this has to run before the
     * tests that grant it (see the order above), on an install that has not been granted it.
     */
    @Test
    fun microphoneAskedOnFirstRecord() {
        assertEquals(
            "run on a fresh install: RECORD_AUDIO is granted already",
            android.content.pm.PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO),
        )
        open().use { scenario ->
            settles()
            // Opening the thread asks for nothing.
            assertEquals(null, dialogButton("permission_deny_button"))
            onView(withId(R.id.mic)).perform(click())
            // The first tap asks, and nothing records yet.
            eventually { assertTrue(dialogButton("permission_deny_button") != null) }
            scenario.onActivity { assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.recording_box).visibility) }
            // Denied: a message, and nothing starts.
            dialogButton("permission_deny_button")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            shows("Microphone access is needed to record")
            scenario.onActivity { assertEquals(android.view.View.GONE, it.findViewById<android.view.View>(R.id.recording_box).visibility) }
            assertEquals(0, source.sentFiles.size)

            // The next tap asks again; allowed, the recording starts, and discarding it sends nothing.
            eventually { scenario.onActivity { assertTrue(it.findViewById<android.view.View>(R.id.mic).isEnabled) } }
            onView(withId(R.id.mic)).perform(click())
            eventually { assertTrue(dialogButton("permission_allow_foreground_only_button", "permission_allow_button") != null) }
            dialogButton("permission_allow_foreground_only_button", "permission_allow_button")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            eventually { onView(withId(R.id.recording_box)).check(matches(isDisplayed())) }
            onView(withId(R.id.record_cancel)).perform(click())
            settles()
            assertEquals(0, source.sentFiles.size)
        }
        assertEquals(emptyList<File>(), captures())
    }
}
