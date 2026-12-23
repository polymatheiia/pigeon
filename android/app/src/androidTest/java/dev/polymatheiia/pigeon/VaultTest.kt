package dev.polymatheiia.pigeon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class VaultTest {
    private val made = mutableListOf<File>()

    @After
    fun remove() = made.forEach { it.delete() }

    private fun file(name: String, dir: String = "engine/media") =
        File(File(context.filesDir, dir).apply { mkdirs() }, name).also { made += it }

    private fun sealed(name: String, bytes: ByteArray, dir: String = "engine/media") =
        file(name + Vault.SUFFIX, dir).also { Vault.write(context, it) { out -> out.write(bytes) } }

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    @Test
    fun whatIsWrittenIsSealedAndReadBack() {
        val data = bytes(3_000_000)
        val f = sealed("vault-a", data)
        assertFalse(String(f.readBytes(), Charsets.ISO_8859_1).contains(String(data, 0, 64, Charsets.ISO_8859_1)))
        Vault.open(context, f).use { assertEquals(3_000_000L, it.size) }
        assertArrayEquals(data, Vault.open(context, f).stream().use { it.readBytes() })
        // Over the 1 MiB that one call into the engine gives, and from the middle.
        val part = ByteArray(2_000_000)
        Vault.open(context, f).use {
            assertEquals(2_000_000, it.readAt(500_000, part, 0, part.size))
            assertEquals(10, it.readAt(2_999_990, ByteArray(100), 0, 100))
            assertEquals(-1, it.readAt(3_000_000, ByteArray(100), 0, 100))
        }
        assertArrayEquals(data.copyOfRange(500_000, 2_500_000), part)
    }

    @Test
    fun aPlainFileIsReadToo() {
        val f = file("vault-plain").apply { writeText("plain") }
        assertEquals("plain", Vault.open(context, f).stream().use { it.readBytes() }.decodeToString())
    }

    @Test
    fun aChangedFileDoesNotOpen() {
        val f = sealed("vault-b", bytes(100))
        f.writeBytes(f.readBytes().also { it[40] = (it[40] + 1).toByte() })
        assertThrows(IOException::class.java) { Vault.open(context, f).close() }
        assertThrows(IOException::class.java) { Vault.open(context, File(f.parentFile, "vault-none.sealed")).close() }
    }

    @Test
    fun aWriteThatFailsLeavesNothing() {
        val f = file("vault-c" + Vault.SUFFIX)
        assertThrows(IllegalStateException::class.java) {
            Vault.write(context, f) { it.write(1); error("stopped") }
        }
        assertFalse(f.exists())
        assertEquals(emptyList<String>(), f.parentFile!!.list()!!.filter { it.endsWith(".tmp") })
    }

    @Test
    fun aPictureAndAVideoSourceAreReadFromASealedFile() {
        val bitmap = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888)
        val f = sealed("vault-p", java.io.ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray())
        val shown = Vault.decode(context, f.path) { 2 }!!
        assertEquals(200 to 100, shown.width to shown.height)
        assertEquals(null, Vault.decode(context, sealed("vault-q", bytes(500)).path) { 1 })

        val sound = sealed("vault-w", wav())
        val retriever = MediaMetadataRetriever()
        Vault.open(context, sound).source().use { source ->
            retriever.setDataSource(source)
            assertEquals("1000", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
            retriever.release()
        }
    }

    private fun wav(): ByteArray {
        val data = ByteArray(16000)
        fun le(value: Int, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
        return "RIFF".toByteArray() + le(36 + data.size, 4) + "WAVEfmt ".toByteArray() + le(16, 4) + le(1, 2) + le(1, 2) +
            le(8000, 4) + le(16000, 4) + le(2, 2) + le(16, 2) + "data".toByteArray() + le(data.size, 4) + data
    }

    // The provider: what another app gets

    @Test
    fun aSealedFileIsHandedOutAsItsContent() {
        val data = bytes(700_000)
        // Every network's own directory, not Messenger's alone.
        for (dir in listOf("engine/media", "whatsapp1/media", "whatsapp2/media", "instagram/media", "telegram/media")) {
            val uri = VaultProvider.uri(context, sealed("vault-h", data, dir), "holiday.mp4", "video/mp4")
            assertEquals("video/mp4", context.contentResolver.getType(uri))
            context.contentResolver.query(uri, null, null, null, null)!!.use {
                it.moveToFirst()
                assertEquals("holiday.mp4", it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
                assertEquals(700_000L, it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)))
            }
            assertArrayEquals(data, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            // Another app may seek.
            context.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                assertEquals(700_000L, fd.statSize)
                java.io.FileInputStream(fd.fileDescriptor).channel.use { channel ->
                    val part = java.nio.ByteBuffer.allocate(1000)
                    assertEquals(1000, channel.read(part, 600_000))
                    assertArrayEquals(data.copyOfRange(600_000, 601_000), part.array())
                }
            }
        }
    }

    @Test
    fun severalFilesAreReadAtOnce() {
        val data = bytes(2_000_000)
        val uri = VaultProvider.uri(context, sealed("vault-m", data), "a.bin", "")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val reads = pool.invokeAll(List(8) { Callable { context.contentResolver.openInputStream(uri)!!.use { it.readBytes() } } })
            reads.forEach { assertArrayEquals(data, it.get()) }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun nothingElseIsHandedOut() {
        val key = File(context.filesDir, "vault-secret").also { made += it; it.writeText("secret") }
        assertThrows(IllegalArgumentException::class.java) { VaultProvider.uri(context, key, "a", "") }
        val good = VaultProvider.uri(context, sealed("vault-n", bytes(10)), "a", "")
        val authority = good.authority
        for (path in listOf(
            "engine/..%2F..%2Fvault-secret", "engine/../../vault-secret", "nowhere/vault-n.sealed", "engine", "", "engine/%2Fetc%2Fhosts",
        )) {
            assertTrue(path, runCatching { context.contentResolver.openInputStream(Uri.parse("content://$authority/$path"))!!.close() }.isFailure)
        }
        // A sealed file is never written from outside.
        assertTrue(runCatching { context.contentResolver.openOutputStream(good, "w")!!.close() }.isFailure)
        // Nor is a plain one that no camera was asked to write.
        val plain = file("vault-o").apply { writeText("plain") }
        assertTrue(runCatching { context.contentResolver.openOutputStream(VaultProvider.uri(context, plain, "a", ""), "w")!!.close() }.isFailure)
        assertEquals("plain", plain.readText())
    }
}
