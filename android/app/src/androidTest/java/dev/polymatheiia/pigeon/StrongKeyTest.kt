package dev.polymatheiia.pigeon

import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/**
 * The key that wraps the others is made in the phone's security chip (StrongBox) where there is one. The chip is played
 * by an ordinary Keystore key here, because an emulator has none; the last test uses the real one.
 */
class StrongKeyTest {
    private val alias = "test-strong"
    private val file = File(context.cacheDir, "strong-test.key")
    private val key = ByteArray(32) { (it * 5 + 1).toByte() }
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private var asked = 0
    private val chip: (KeyGenParameterSpec.Builder) -> Unit = { asked++ }
    private val none: (KeyGenParameterSpec.Builder) -> Unit = { asked++; throw StrongBoxUnavailableException() }
    private val failing: (KeyGenParameterSpec.Builder) -> Unit = { asked++; throw ProviderException("busy") }

    @Before @After
    fun clean() {
        file.delete()
        File(file.path + ".new").delete()
        for (name in listOf(alias, strong)) store.deleteEntry(name)
    }

    private val strong get() = alias + KeystoreWrap.STRONG

    @Test
    fun aNewKeyIsWrappedInTheChip() {
        val wrapped = KeystoreWrap(alias, chip).wrap(key)
        assertTrue(store.containsAlias(strong))
        assertFalse(store.containsAlias(alias))
        assertArrayEquals(key, KeystoreWrap(alias, chip).unwrap(wrapped))
    }

    @Test
    fun aPhoneWithoutTheChipWorksAsBeforeAndIsAskedOnce() {
        val wrap = KeystoreWrap(alias, none)
        val wrapped = wrap.wrap(key)
        assertArrayEquals(key, wrap.unwrap(wrapped))
        assertNull(wrap.stronger(wrapped, key))
        assertNull(wrap.stronger(wrapped, key))
        assertFalse(store.containsAlias(strong))
        assertEquals(1, asked)
    }

    @Test
    fun aChipThatFailsDoesNotStopTheApp() {
        val wrap = KeystoreWrap(alias, failing)
        assertArrayEquals(key, wrap.unwrap(wrap.wrap(key)))
        assertArrayEquals(key, DatabaseKey.loadOrMake(file.apply { writeBytes(wrap.wrap(key)) }, wrap))
    }

    @Test
    fun anOlderKeyMovesToTheChipAndStaysTheSame() {
        file.writeBytes(KeystoreWrap(alias, none).wrap(key))
        val before = file.readBytes()
        assertArrayEquals(key, DatabaseKey.loadOrMake(file, KeystoreWrap(alias, chip)))
        val moved = file.readBytes()
        assertFalse(before.contentEquals(moved))
        // It is the chip's now: without the old wrapper it opens still. And it moves only once.
        store.deleteEntry(alias)
        assertArrayEquals(key, DatabaseKey.loadOrMake(file, KeystoreWrap(alias, chip)))
        assertArrayEquals(moved, file.readBytes())
    }

    @Test
    fun anotherKeyFileWithTheOldWrapperStillOpens() {
        // Every network's key has the same wrapper, and they do not move at the same time.
        val other = KeystoreWrap(alias, none).wrap(key)
        KeystoreWrap(alias, chip).wrap(ByteArray(32))
        assertArrayEquals(key, KeystoreWrap(alias, chip).unwrap(other))
    }

    @Test
    fun aMoveThatCannotBeWrittenLeavesTheKeyAsItWas() {
        val before = KeystoreWrap(alias, none).wrap(key)
        file.writeBytes(before)
        // A directory where the new file would be written.
        val blocked = File(file.path + ".new").apply { mkdirs() }
        assertArrayEquals(key, DatabaseKey.loadOrMake(file, KeystoreWrap(alias, chip)))
        assertArrayEquals(before, file.readBytes())
        blocked.delete()
    }

    @Test
    fun aBrokenKeyIsAnErrorAndStays() {
        val broken = KeystoreWrap(alias, none).wrap(key).also { it[20] = (it[20] + 1).toByte() }
        file.writeBytes(broken)
        assertThrows(Exception::class.java) { DatabaseKey.loadOrMake(file, KeystoreWrap(alias, chip)) }
        assertArrayEquals(broken, file.readBytes())
    }

    @Test
    fun networksThatStartTogetherShareOneChipKey() {
        // A second key under the same name would take the place of the first, and what that had wrapped would be lost.
        val slow: (KeyGenParameterSpec.Builder) -> Unit = { Thread.sleep(100) }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(5)
        try {
            val wrapped = pool.invokeAll(List(5) { java.util.concurrent.Callable { KeystoreWrap(alias, slow).wrap(key) } }).map { it.get() }
            wrapped.forEach { assertArrayEquals(key, KeystoreWrap(alias, slow).unwrap(it)) }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun theBackupKeyMovesToo() {
        file.writeBytes(KeystoreWrap(alias, none).wrap(key))
        assertArrayEquals(key, BackupKey(file, alias, chip).load())
        store.deleteEntry(alias)
        assertArrayEquals(key, BackupKey(file, alias, chip).load())
    }

    @Test
    fun theRealChipHoldsTheKeyWhereThereIsOne() {
        val has = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        val wrap = KeystoreWrap(alias)
        assertArrayEquals(key, wrap.unwrap(wrap.wrap(key)))
        assumeTrue("no StrongBox on this device", has && android.os.Build.VERSION.SDK_INT >= 31)
        val made = store.getKey(strong, null) as SecretKey
        val info = SecretKeyFactory.getInstance(made.algorithm, "AndroidKeyStore").getKeySpec(made, KeyInfo::class.java) as KeyInfo
        assertEquals(KeyProperties.SECURITY_LEVEL_STRONGBOX, info.securityLevel)
    }
}
