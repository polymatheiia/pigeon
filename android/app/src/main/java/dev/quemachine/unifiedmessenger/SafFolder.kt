package dev.quemachine.unifiedmessenger

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import dev.quemachine.unifiedmessenger.mobile.BackupFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream

/** The files of one folder, by display name. The real one is the folder the owner picked. */
interface Documents {
    /** Display name to document id. */
    fun children(): Map<String, String>
    fun create(name: String): String
    fun input(id: String): InputStream
    fun output(id: String): OutputStream
    fun delete(id: String)

    /** Returns the id the document has afterwards. */
    fun rename(id: String, name: String): String
}

private const val PART = ".part"

/**
 * The backup folder over [Documents]. A file is written under "name.part" and given its name when whole, so a cut
 * run leaves either the old file or a part that no listing shows. Between removing the old file and the rename there
 * is a moment when neither is under the name; the next run then writes that piece afresh from the store.
 */
class SafFolder(private val documents: Documents) : BackupFolder {
    override fun list(): String = documents.children().keys.filter { !it.endsWith(PART) }.joinToString("\n")

    override fun get(name: String, dst: String) {
        val id = documents.children()[name] ?: throw FileNotFoundException("no such backup file")
        documents.input(id).use { input -> File(dst).outputStream().use { input.copyTo(it) } }
    }

    override fun put(name: String, src: String) {
        require(name.isNotEmpty() && '/' !in name && !name.endsWith(PART)) { "bad file name" }
        // One listing for the whole put: a listing is a query to the provider, and nothing else writes here meanwhile.
        val before = documents.children()
        before[name + PART]?.let { documents.delete(it) }
        val part = documents.create(name + PART)
        try {
            documents.output(part).use { out ->
                File(src).inputStream().use { it.copyTo(out) }
                out.flush()
            }
            before[name]?.let { documents.delete(it) }
            documents.rename(part, name)
        } catch (e: Exception) {
            runCatching { documents.delete(part) }
            throw e
        }
    }

    override fun delete(name: String) {
        documents.children()[name]?.let { documents.delete(it) }
    }
}

/** The folder behind a tree URI the owner picked. */
class TreeDocuments(private val resolver: ContentResolver, private val tree: Uri) : Documents {
    private val root = DocumentsContract.getTreeDocumentId(tree)

    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override fun children(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root)
        resolver.query(
            children,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            while (cursor.moveToNext()) out[cursor.getString(1)] = cursor.getString(0)
        } ?: throw java.io.IOException("the folder cannot be listed")
        return out
    }

    override fun create(name: String): String {
        val created = DocumentsContract.createDocument(resolver, uri(root), "application/octet-stream", name)
            ?: throw java.io.IOException("cannot create a file in the folder")
        return DocumentsContract.getDocumentId(created)
    }

    override fun input(id: String): InputStream =
        resolver.openInputStream(uri(id)) ?: throw FileNotFoundException("cannot read a backup file")

    override fun output(id: String): OutputStream =
        resolver.openOutputStream(uri(id), "wt") ?: throw java.io.IOException("cannot write a backup file")

    override fun delete(id: String) {
        DocumentsContract.deleteDocument(resolver, uri(id))
    }

    override fun rename(id: String, name: String): String {
        val renamed = DocumentsContract.renameDocument(resolver, uri(id), name)
            ?: throw java.io.IOException("cannot rename a backup file")
        return DocumentsContract.getDocumentId(renamed)
    }
}
