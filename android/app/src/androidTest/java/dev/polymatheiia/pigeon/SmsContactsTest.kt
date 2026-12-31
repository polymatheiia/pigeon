package dev.polymatheiia.pigeon

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.graphics.Bitmap
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class SmsContactsTest {
    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202559" + (now % 900 + 100) + "1"
    private val name = "Zofia Test $now"
    private val written = mutableListOf<String>()
    private val contacts = mutableListOf<Long>()
    private lateinit var source: SmsSource

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        source = SmsSource(context) { _, _ -> }
    }

    @After
    fun stop() {
        if (!SmsRole.offered(context)) return
        source.close()
        deleteSms(written)
        asShell { for (id in contacts) context.contentResolver.delete(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), null, null) }
        Engine.reset()
    }

    /** Writing contacts is the test's business, not the app's: it is done with the shell's permission. */
    private fun <T> asShell(block: () -> T): T {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity(Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CONTACTS)
        return try { block() } finally { automation.dropShellPermissionIdentity() }
    }

    private fun contact(photo: ByteArray? = null) = asShell {
        fun data(kind: String) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
            .withValueBackReference(Data.RAW_CONTACT_ID, 0).withValue(Data.MIMETYPE, kind)
        val operations = arrayListOf(
            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_TYPE, null).withValue(RawContacts.ACCOUNT_NAME, null).build(),
            data(StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name).build(),
            data(Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, number).withValue(Phone.TYPE, Phone.TYPE_MOBILE).build(),
        )
        if (photo != null) operations += data(Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, photo).build()
        val made = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, operations)
        contacts += ContentUris.parseId(made.first().uri!!)
    }

    private fun text() {
        written += putSms(number, "hello $now", now)
    }

    private fun thread() = Telephony.Threads.getOrCreateThreadId(context, number).toString()
    private fun shown() = source.chats().single { it.key.id == thread() }

    @Test
    fun aThreadTakesTheContactsName() {
        text()
        assertEquals(number, shown().name)
        // A contact saved while the list is open is seen.
        contact()
        eventually { assertEquals(name, shown().name) }
        assertEquals(number, shown().phone)
        assertEquals(name, source.searchMessages("Zofia Test $now").first().chatName)
    }

    @Test
    fun withoutPermissionTheNumberIsShown() {
        contact()
        text()
        SmsContacts.allowed = { false }
        SmsContacts.forget()
        assertEquals(number, shown().name)
        assertEquals("", source.profilePicture(thread()))
        assertEquals(emptyList<Person>(), source.search("Zofia"))
    }

    @Test
    fun aThreadTakesTheContactsPicture() {
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(-0xff0100) }.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        contact(bytes)
        text()
        eventually {
            val path = source.profilePicture(thread())
            assertNotNull(Vault.decode(context, path) { 1 })
        }
    }

    @Test
    fun newChatFindsAContactByName() {
        contact()
        eventually { assertEquals(listOf(Person(number, name)), source.search("Zofia Test $now")) }
        val chat = source.startChat(number)
        assertEquals(name, source.chats().single { it.key.id == chat }.name)
    }

    @Test
    fun aSameNumberOnWhatsAppIsSuggested() {
        contact()
        text()
        val whatsapp = FakeSource("whatsapp", "WhatsApp")
        whatsapp.addChat("w1", name, phone = number)
        val fake = FakeEngineApi()
        useFake(fake, whatsapp)
        Engine.builtIn = { c -> Engine.smsSources(c) }
        val api = Engine.api(context)
        Engine.refreshSms(context)
        eventually {
            val pair = Engine.inbox(api).suggestions(api).single { s -> s.a.key.id == thread() || s.b.key.id == thread() }
            assertEquals("phone", pair.reason)
        }
    }
}
