package dev.polymatheiia.pigeon

import android.app.role.RoleManager
import android.content.ContentUris
import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsReceiveTest {
    private val written = mutableListOf<String>()

    @Before
    fun hold() {
        assumeSmsEmulator()
        holdSmsRole()
    }

    @After
    fun remove() = deleteSms(written)

    private fun receive(vararg parts: Incoming): String = SmsReceive.handle(context, parts.toList())!!.also { written += it }

    private fun row(id: String): Map<String, String?> {
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id.removePrefix("s").toLong())
        return context.contentResolver.query(uri, null, null, null, null)!!.use { cursor ->
            check(cursor.moveToFirst()) { "no row $id" }
            cursor.columnNames.indices.associate { cursor.getColumnName(it) to cursor.getString(it) }
        }
    }

    @Test
    fun partsOfOneMessageAreStoredOnce() {
        val id = receive(Incoming("+12025550100", "ab", 1_000, -1), Incoming("+12025550100", "cd", 1_000, -1))
        val row = row(id)
        assertEquals("abcd", row[Telephony.Sms.BODY])
        assertEquals("+12025550100", row[Telephony.Sms.ADDRESS])
        assertEquals(Telephony.Sms.MESSAGE_TYPE_INBOX.toString(), row[Telephony.Sms.TYPE])
        assertEquals("0", row[Telephony.Sms.READ])
        assertNotEquals("0", row[Telephony.Sms.THREAD_ID])
    }

    @Test
    fun aNamedSenderIsKeptAsWritten() {
        assertEquals("MYBANK", row(receive(Incoming("MYBANK", "hello", 1_000, -1)))[Telephony.Sms.ADDRESS])
    }

    @Test
    fun theAppQualifiesOnlyWithTheGate() {
        assertTrue(context.getSystemService(RoleManager::class.java).isRoleAvailable(RoleManager.ROLE_SMS))
        assertTrue(SmsRole.held(context))
    }

    @Test
    fun aRefusedInsertIsNotAStoredMessage() {
        // What Android answers an app that may not write: nothing was stored.
        assertEquals(null, SmsStore.idOf(android.net.Uri.parse("content://sms/inbox/0")))
        assertEquals("s12", SmsStore.idOf(android.net.Uri.parse("content://sms/inbox/12")))
    }
}
