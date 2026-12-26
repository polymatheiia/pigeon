package dev.polymatheiia.pigeon

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import dev.polymatheiia.pigeon.mobile.BackupFolder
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
private const val OLD = ".old"

/**
 * The backup folder over [Documents]. A file is written under "name.part" and given its name when whole. The file it
 * replaces is first moved to "name.old" and deleted only after that, so there is no moment without a whole copy: a run
 * that is cut short between the two leaves the old one, which is listed and read as "name" until the next put.
 */
class SafFolder(private val documents: Documents) : BackupFolder {
    override fun list(): String =
        documents.children().keys.filter { !it.endsWith(PART) }.map { it.removeSuffix(OLD) }.distinct().joinToString("\n")

    override fun get(name: String, dst: String) {
        val children = documents.children()
        val id = children[name] ?: children[name + OLD] ?: throw FileNotFoundException("no such backup file")
        documents.input(id).use { input -> File(dst).outputStream().use { input.copyTo(it) } }
    }

    override fun put(name: String, src: String) {
        require(name.isNotEmpty() && '/' !in name && !name.endsWith(PART) && !name.endsWith(OLD)) { "bad file name" }
        // One listing for the whole put: a listing is a query to the provider, and nothing else writes here meanwhile.
        val before = documents.children()
        before[name + PART]?.let { documents.delete(it) }
        val part = documents.create(name + PART)
        var aside = before[name + OLD]
        try {
            documents.output(part).use { out ->
                File(src).inputStream().use { it.copyTo(out) }
                out.flush()
            }
            val current = before[name]
            if (current != null) {
                // The name holds a whole file, so what an earlier cut run set aside is not needed.
                aside?.let { documents.delete(it) }
                aside = documents.rename(current, name + OLD)
            }
            try {
                documents.rename(part, name)
            } catch (e: Exception) {
                if (current != null) aside?.let { runCatching { documents.rename(it, name) } }
                throw e
            }
        } catch (e: Exception) {
            runCatching { documents.delete(part) }
            throw e
        }
        // The new file is in place: a copy that cannot be deleted now goes with the next put.
        aside?.let { runCatching { documents.delete(it) } }
    }

    override fun delete(name: String) {
        val children = documents.children()
        // The old copy first, so that a cut run does not leave it to stand for a file that was deleted.
        children[name + OLD]?.let { documents.delete(it) }
        children[name]?.let { documents.delete(it) }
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
