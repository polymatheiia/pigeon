package dev.polymatheiia.pigeon

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// A notification's tag is read by every app with access to notifications, and a chat's address can hold a phone number.
// The tag is therefore the address encrypted with a key that never leaves the app's own files: the same chat always has
// the same tag, so it is found again after a restart, and no table of them has to be kept.

private const val FILE = "notification-tags"
private const val KEY = "key"
private const val AES_BYTES = 32
private const val MAC_BYTES = 32
private const val IV_BYTES = 12
private const val TAG_BITS = 128

/** Addresses are padded to a multiple of this, so that the length of a number or an id does not show. */
private const val BLOCK = 128

private const val FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

@Volatile private var made: ByteArray? = null

private fun key(context: Context): ByteArray = made ?: synchronized(FILE) {
    val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    val stored = prefs.getString(KEY, null)?.let { Base64.decode(it, FLAGS) }?.takeIf { it.size == AES_BYTES + MAC_BYTES }
    (stored ?: ByteArray(AES_BYTES + MAC_BYTES).also {
        SecureRandom().nextBytes(it)
        // Written before any tag is shown: a tag without its key could not be read again.
        prefs.edit().putString(KEY, Base64.encodeToString(it, FLAGS)).commit()
    }).also { made = it }
}

private fun cipher(mode: Int, key: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
    init(mode, SecretKeySpec(key, 0, AES_BYTES, "AES"), GCMParameterSpec(TAG_BITS, iv))
}

fun notificationTag(context: Context, address: Uri): String {
    val key = key(context)
    val text = address.toString().toByteArray()
    val padded = text.copyOf((text.size / BLOCK + 1) * BLOCK)
    // The nonce comes from the address itself: two addresses never share one, and one address has one tag.
    val iv = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, AES_BYTES, MAC_BYTES, "HmacSHA256"))
        doFinal(padded).copyOf(IV_BYTES)
    }
    return Base64.encodeToString(iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(padded), FLAGS)
}

/** The address a tag of ours stands for, or null: a network's name, or what an older version posted. */
fun notificationAddress(context: Context, tag: String?): Uri? = runCatching {
    val bytes = Base64.decode(tag!!, FLAGS)
    val padded = cipher(Cipher.DECRYPT_MODE, key(context), bytes.copyOf(IV_BYTES)).doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    Uri.parse(String(padded).trimEnd('\u0000'))
}.getOrNull()
