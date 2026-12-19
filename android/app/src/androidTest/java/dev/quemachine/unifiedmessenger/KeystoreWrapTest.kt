package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** The one place a key is wrapped by the Keystore: the database key and the backup key both use it. */
class KeystoreWrapTest {
    @Test
    fun aKeyIsWrappedAndComesBackAndTheWrappedBytesAreNotTheKey() {
        val wrap = KeystoreWrap("test-wrapper-a")
        val key = ByteArray(32) { it.toByte() }
        val wrapped = wrap.wrap(key)
        assertFalse(wrapped.toList().containsAll(key.toList()) && wrapped.size == key.size)
        assertArrayEquals(key, wrap.unwrap(wrapped))
    }

    @Test
    fun anotherWrapperCannotOpenIt() {
        val key = ByteArray(32) { 7 }
        val wrapped = KeystoreWrap("test-wrapper-b").wrap(key)
        KeystoreWrap("test-wrapper-c").wrap(ByteArray(32))
        assertNull(KeystoreWrap("test-wrapper-c").unwrapOrNull(wrapped))
    }
}
