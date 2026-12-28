package com.ncmconverter.backend

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/**
 * Tiny read/write SAF provider used only by the instrumented tests. It exposes
 * `context.cacheDir/test-tree` as a single tree root and implements the DocumentsContract
 * operations the backend uses: list children, create file/dir, open for read, open with `"wt"`
 * for overwrite, and delete. The tree URI is built directly with
 * [DocumentsContract.buildTreeDocumentUri], so no user interaction is needed.
 *
 * Behaviour switches for tests:
 *  - [rejectWt]: make `openDocument(..., "wt")` throw (provider that can't overwrite in place);
 *  - [failCreateNames]: make createDocument fail for the given display names;
 *  - [autoRename]: mimic ExternalStorageProvider by adding ` (1)` on name conflicts.
 */
class TestDocumentsProvider : DocumentsProvider() {

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val row = cursor.newRow()
        val values = mapOf<String, Any?>(
            Root.COLUMN_ROOT_ID to ROOT_ID,
            Root.COLUMN_DOCUMENT_ID to ROOT_ID,
            Root.COLUMN_TITLE to "NCM test tree",
            Root.COLUMN_FLAGS to (Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD),
            Root.COLUMN_ICON to android.R.drawable.ic_menu_manage,
            Root.COLUMN_MIME_TYPES to "*/*",
            Root.COLUMN_AVAILABLE_BYTES to rootDir(providerContext()).usableSpace,
        )
        for (column in cursor.columnNames) row.add(values[column])
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val file = fileForDoc(documentId)
        if (!file.exists()) throw FileNotFoundException("no such document: $documentId")
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        addDocumentRow(cursor, documentId, file)
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        if (rejectQueries) throw SecurityException("test provider: query permission denied")
        val parent = fileForDoc(parentDocumentId)
        if (!parent.isDirectory) throw FileNotFoundException("not a directory: $parentDocumentId")
        val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val children = parent.listFiles()?.sortedBy { it.name } ?: emptyList()
        for (child in children) {
            val docId = docIdFor(relativePathOf(parentDocumentId), child.name)
            addDocumentRow(cursor, docId, child)
        }
        return cursor
    }

    override fun getDocumentType(documentId: String): String = mimeTypeOf(fileForDoc(documentId))

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId == ROOT_ID) return documentId == ROOT_ID || documentId.startsWith("$ROOT_ID/")
        return documentId == parentDocumentId || documentId.startsWith("$parentDocumentId/")
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (displayName.contains('/') || displayName == "." || displayName == "..") {
            throw IllegalArgumentException("invalid display name: $displayName")
        }
        val parent = fileForDoc(parentDocumentId)
        if (!parent.isDirectory) throw FileNotFoundException("parent is not a directory: $parentDocumentId")
        if (displayName in failCreateNames) {
            throw IllegalStateException("simulated create failure for $displayName")
        }
        // Mirror ExternalStorageProvider/FileUtils.splitFileName: a known MIME type forces its
        // canonical extension. `text/plain` + "song.lrc" becomes "song.lrc.txt" in reality, which
        // is why .lrc documents must be created as application/octet-stream (no canonical
        // extension) to keep the exact display name.
        var name = displayName
        if (mimeType == "text/plain" && !name.endsWith(".txt")) name = "$name.txt"
        var target = File(parent, name)
        if (target.exists()) {
            if (!autoRename) throw IllegalStateException("already exists: $displayName")
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var i = 1
            while (target.exists()) {
                name = "$stem ($i)$ext"
                target = File(parent, name)
                i++
            }
        }
        if (mimeType == Document.MIME_TYPE_DIR) {
            if (!target.mkdirs()) throw IllegalStateException("cannot create directory $name")
        } else {
            parent.mkdirs()
            if (!target.createNewFile()) throw IllegalStateException("cannot create file $name")
        }
        return docIdFor(relativePathOf(parentDocumentId), name)
    }

    override fun deleteDocument(documentId: String) {
        if (rejectDelete) throw UnsupportedOperationException("test provider: deletion refused")
        val file = fileForDoc(documentId)
        if (!file.exists()) throw FileNotFoundException("no such document: $documentId")
        if (!file.deleteRecursively()) throw IllegalStateException("cannot delete $documentId")
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val file = fileForDoc(documentId)
        if (!file.isFile) throw FileNotFoundException("not a file: $documentId")
        if (rejectWt && mode == "wt") {
            throw UnsupportedOperationException("test provider: openOutputStream(\"wt\") is not supported")
        }
        if (mode in failAfterOpenModes) {
            // Model a provider which truncates successfully but fails on the first write.
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE).close()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val flags = when (mode) {
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "w" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            "wt" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            "wa" -> ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_APPEND
            "rw" -> ParcelFileDescriptor.MODE_READ_WRITE
            "rwt" -> ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            else -> throw IllegalArgumentException("unsupported mode: $mode")
        }
        return ParcelFileDescriptor.open(file, flags)
    }

    private fun addDocumentRow(cursor: MatrixCursor, documentId: String, file: File) {
        val isDir = file.isDirectory
        val values = mapOf<String, Any?>(
            Document.COLUMN_DOCUMENT_ID to documentId,
            Document.COLUMN_DISPLAY_NAME to if (documentId == ROOT_ID) rootDisplayName else file.name,
            Document.COLUMN_MIME_TYPE to mimeTypeOf(file),
            Document.COLUMN_SIZE to if (isDir) null else file.length(),
            Document.COLUMN_LAST_MODIFIED to file.lastModified(),
            Document.COLUMN_FLAGS to if (isDir) {
                Document.FLAG_DIR_SUPPORTS_CREATE
            } else {
                Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE
            },
        )
        val row = cursor.newRow()
        for (column in cursor.columnNames) row.add(values[column])
    }

    private fun mimeTypeOf(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        return when (file.extension.lowercase()) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "lrc", "txt" -> "text/plain"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
    }

    private fun providerContext(): Context = context ?: error("provider has no context")

    private fun rootDir(context: Context): File = File(context.cacheDir, TREE_DIR_NAME)

    private fun fileForDoc(documentId: String): File {
        val rel = relativePathOf(documentId)
        val base = rootDir(providerContext())
        val file = if (rel.isEmpty()) base else File(base, rel)
        return file
    }

    private fun relativePathOf(documentId: String): String {
        if (documentId == ROOT_ID) return ""
        val prefix = "$ROOT_ID/"
        require(documentId.startsWith(prefix)) { "unsupported document id: $documentId" }
        val rel = documentId.removePrefix(prefix)
        require(rel.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "unsafe document id: $documentId" }
        return rel
    }

    private fun docIdFor(parentRel: String, name: String): String =
        if (parentRel.isEmpty()) "$ROOT_ID/$name" else "$ROOT_ID/$parentRel/$name"

    companion object {
        const val AUTHORITY = "com.ncmconverter.backend.test.documents"
        const val ROOT_ID = "root"
        private const val TREE_DIR_NAME = "test-tree"

        /** Test switches; reset in each test's setup. */
        @Volatile
        var rejectWt: Boolean = false

        @Volatile
        var failAfterOpenModes: Set<String> = emptySet()

        @Volatile
        var rejectDelete: Boolean = false

        /** Make child queries throw [SecurityException] (simulates a lost/denied tree grant). */
        @Volatile
        var rejectQueries: Boolean = false

        /** Display name reported for the tree root; lets tests model picking Music or LRC itself. */
        @Volatile
        var rootDisplayName: String = "NCM test tree"

        @Volatile
        var autoRename: Boolean = true

        @Volatile
        var failCreateNames: MutableSet<String> = mutableSetOf()

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_MIME_TYPES,
            Root.COLUMN_AVAILABLE_BYTES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )

        fun rootDir(context: Context): File = File(context.cacheDir, TREE_DIR_NAME)

        fun treeUri(): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_ID)

        fun documentUri(relativePath: String): Uri =
            DocumentsContract.buildDocumentUri(AUTHORITY, docId(relativePath))

        fun docId(relativePath: String): String =
            if (relativePath.isEmpty()) ROOT_ID else "$ROOT_ID/$relativePath"

        fun fileFor(context: Context, relativePath: String): File {
            val base = rootDir(context)
            val file = if (relativePath.isEmpty()) base else File(base, relativePath)
            file.parentFile?.mkdirs()
            return file
        }

        /** Resets the provider tree and behaviour switches. */
        fun reset(context: Context) {
            rootDir(context).deleteRecursively()
            rootDir(context).mkdirs()
            rejectWt = false
            failAfterOpenModes = emptySet()
            rejectDelete = false
            rejectQueries = false
            rootDisplayName = "NCM test tree"
            autoRename = true
            failCreateNames = mutableSetOf()
        }

        /** Writes [text] to a file inside the provider tree and returns the relative path. */
        fun writeText(context: Context, relativePath: String, text: String): File =
            fileFor(context, relativePath).apply {
                parentFile?.mkdirs()
                writeText(text)
            }

        /** Writes raw [bytes] to a file inside the provider tree. */
        fun writeBytes(context: Context, relativePath: String, bytes: ByteArray): File =
            fileFor(context, relativePath).apply {
                parentFile?.mkdirs()
                writeBytes(bytes)
            }
    }
}
