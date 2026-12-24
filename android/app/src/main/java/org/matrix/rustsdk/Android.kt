package org.matrix.rustsdk

/**
 * The Matrix SDK's way to the Java side, under the name its native code looks for. [init] hands it the app's context,
 * which it needs to check a server's certificate as Android does.
 */
object Android {
    @JvmStatic
    external fun init(context: android.content.Context)
}
