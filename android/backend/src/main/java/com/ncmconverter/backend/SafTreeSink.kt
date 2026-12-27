package com.ncmconverter.backend

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** A SAF/document-provider failure that should be reported to the caller as a readable message. */
internal class SafException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Resolves a tree URI (from `ACTION_OPEN_DOCUMENT_TREE`) or a plain document URI into the URIs
 * needed to list children and address documents. Tree URIs are the normal case; plain document
 * URIs are accepted so callers can hand in a single-folder document grant as well.
 */
internal class TreeLocation(val treeUri: Uri) {
    val isTree: Boolean
    val rootDocumentId: String
    private val authority: String

    init {
        authority = treeUri.authority ?: throw SafException("目录 URI 缺少 authority：$treeUri")
        val treeId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            null
        }
        if (treeId != null) {
            isTree = true
            rootDocumentId = treeId
        } else {
            val docId = try {
                DocumentsContract.getDocumentId(treeUri)
            } catch (e: Exception) {
                throw SafException("不是有效的 SAF 目录 URI：$treeUri", e)
            }
            isTree = false
            rootDocumentId = docId
        }
    }

    fun documentUri(documentId: String): Uri =
        if (isTree) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        } else {
            DocumentsContract.buildDocumentUri(authority, documentId)
        }

    fun childrenUri(documentId: String): Uri =
        if (isTree) {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        } else {
            DocumentsContract.buildChildDocumentsUri(authority, documentId)
        }
}

/**
 * [TreeSink] backed by the Storage Access Framework.
 *
 * Everything goes through [DocumentsContract] + [ContentResolver] directly (no `DocumentFile`
 * wrapper, no storage permissions). The provider's tree is enumerated once on [open]:
 *  - every pre-existing file becomes an entry of [existingNames] (relative `/` paths);
 *  - directory document IDs are cached so files can be created/overwritten without re-listing.
 *
 * Write semantics:
 *  - [createFile]: `DocumentsContract.createDocument` then `openOutputStream(uri, "w")`. On write
 *    failure the new document is deleted. If the provider auto-renamed the file, the actual
 *    relative path is returned in [SinkResult.Success].
 *  - [overwriteFile]: back up the old bytes before opening "wt". Restore on failure; never
 *    delete the original document. The backup must survive normal job cache cleanup.
 */
internal class SafTreeSink private constructor(
    private val resolver: ContentResolver,
    private val location: TreeLocation,
    override val existingNames: MutableSet<String>,
    private val directories: MutableMap<String, DirectoryNode>,
    private val backupDir: File,
    private val inputIds: Set<String>,
) : TreeSink {

    private data class Child(
        val documentId: String,
        val displayName: String,
        val mimeType: String,
        val isDirectory: Boolean,
    )

    private class DirectoryNode(
        val documentId: String,
        val children: MutableMap<String, Child> = LinkedHashMap(),
    )

    override fun createFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult {
        val rel = FileNames.normalizeRelativePath(relativePath)
            ?: return SinkResult.Failure("非法输出路径：$relativePath")
        val parentRel = FileNames.parentDir(rel)
        val name = FileNames.fileName(rel)
        val parent = try {
            ensureDirectory(parentRel)
        } catch (e: SafException) {
            return SinkResult.Failure(e.message ?: "无法创建输出目录")
        }
        val parentUri = location.documentUri(parent.documentId)
        val createdUri = try {
            DocumentsContract.createDocument(resolver, parentUri, mimeType, name)
        } catch (e: Exception) {
            return SinkResult.Failure("无法创建文件 $rel：${describe(e)}")
        } ?: return SinkResult.Failure("文件提供方拒绝创建文件：$rel")

        val docId = try {
            DocumentsContract.getDocumentId(createdUri)
        } catch (_: Exception) {
            ""
        }
        val actualName = queryDisplayName(createdUri) ?: name

        try {
            writeDocument(createdUri, sourceFile, "w")
        } catch (e: Exception) {
            val deleted = runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }.getOrDefault(false)
            return SinkResult.Failure(
                "写入文件失败 $rel：${describe(e)}" +
                    if (deleted) "（已清理未完成的文件）" else "（清理未完成）"
            )
        }

        val actualRel = FileNames.join(parentRel, actualName)
        if (docId.isNotEmpty() && FileNames.isSafeDisplayName(actualName)) {
            parent.children[actualName] = Child(docId, actualName, mimeType, false)
        }
        existingNames.add(actualRel)
        return SinkResult.Success(actualRel, createdUri.toString())
    }

    override fun overwriteFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult {
        val rel = FileNames.normalizeRelativePath(relativePath)
            ?: return SinkResult.Failure("非法输出路径：$relativePath")
        val parentRel = FileNames.parentDir(rel)
        val name = FileNames.fileName(rel)
        val parent = try {
            ensureDirectory(parentRel)
        } catch (e: SafException) {
            return SinkResult.Failure(e.message ?: "无法创建输出目录")
        }
        val child = parent.children[name]
            ?: return SinkResult.Missing("目标文件不存在：$rel")
        if (child.isDirectory) {
            return SinkResult.Failure("目标路径是目录，无法覆盖：$rel")
        }
        if (child.documentId in inputIds) {
            return SinkResult.Failure("目标是本次导入的源文件，请更换输出目录或选择重命名：$rel")
        }
        val docUri = location.documentUri(child.documentId)
        val backup = try {
            backupDir.mkdirs()
            File.createTempFile("original-", ".bak", backupDir)
        } catch (e: IOException) {
            return SinkResult.Failure("无法创建覆盖备份：$rel：${describe(e)}")
        }
        var keepBackup = false
        try {
            try {
                copyUriToFile(resolver, docUri, backup)
            } catch (e: IOException) {
                // FileNotFoundException may also mean a denied grant. Only recreate a name
                // after a complete, fresh listing confirms it really disappeared.
                if (e.cause is FileNotFoundException && confirmedMissing(parent, name)) {
                    parent.children.remove(name)
                    existingNames.remove(rel)
                    return SinkResult.Missing("目标文件不存在：$rel")
                }
                return SinkResult.Failure("无法备份原文件，未覆盖：$rel：${describe(e)}")
            }
            val output = try {
                resolver.openOutputStream(docUri, "wt") ?: throw IOException("输出流为空")
            } catch (e: Exception) {
                return SinkResult.Failure("无法覆盖已有文件（wt）：$rel：${describe(e)}")
            }
            try {
                output.use { out -> sourceFile.inputStream().use { it.copyTo(out, COPY_BUFFER_BYTES) } }
            } catch (e: Exception) {
                val reason = "覆盖写入失败：$rel：${describe(e)}"
                // Some providers reject write-only descriptors but support read/write.
                for (mode in listOf("rwt", "wt")) {
                    if (runCatching { writeDocument(docUri, backup, mode) }.isSuccess) {
                        return SinkResult.Failure("$reason（已恢复原文件）")
                    }
                }
                keepBackup = true
                val recoveryPath = FileNames.join(parentRel, backup.name)
                val copy = createFile(recoveryPath, "application/octet-stream", backup)
                val savedAt = if (copy is SinkResult.Success) {
                    keepBackup = false
                    copy.actualRelativePath
                } else {
                    backup.absolutePath
                }
                return SinkResult.Failure("$reason（恢复失败，原文件备份：$savedAt）")
            }
            return SinkResult.Success(rel, docUri.toString())
        } finally {
            if (!keepBackup) backup.delete()
        }
    }

    private fun confirmedMissing(parent: DirectoryNode, name: String): Boolean {
        val uri = location.childrenUri(parent.documentId)
        return try {
            resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                val column = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return false
                while (cursor.moveToNext()) {
                    if (cursor.isNull(column) || cursor.getString(column) == name) return false
                }
                true
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    override fun deleteFile(relativePath: String): Boolean {
        val rel = FileNames.normalizeRelativePath(relativePath) ?: return false
        val parentRel = FileNames.parentDir(rel)
        val name = FileNames.fileName(rel)
        val parent = directories[parentRel] ?: return false
        val child = parent.children[name] ?: return false
        if (child.isDirectory) return false
        val docUri = location.documentUri(child.documentId)
        val deleted = try {
            DocumentsContract.deleteDocument(resolver, docUri)
        } catch (_: Exception) {
            false
        }
        if (deleted) {
            parent.children.remove(name)
            existingNames.remove(rel)
        }
        return deleted
    }

    private fun ensureDirectory(dirRel: String): DirectoryNode {
        if (dirRel.isEmpty()) {
            return directories[""] ?: throw SafException("输出目录尚未初始化")
        }
        directories[dirRel]?.let { return it }
        val parentRel = FileNames.parentDir(dirRel)
        val name = FileNames.fileName(dirRel)
        val parent = ensureDirectory(parentRel)
        val existingChild = parent.children[name]
        if (existingChild != null) {
            if (!existingChild.isDirectory) {
                throw SafException("输出路径被同名文件占用：$dirRel")
            }
            // Present in the tree but missing from the cache (defensive; enumeration normally
            // records every directory). Do not re-list here: creates under it will still be
            // attempted and the provider's answer is authoritative.
            val node = DirectoryNode(existingChild.documentId)
            directories[dirRel] = node
            return node
        }
        val parentUri = location.documentUri(parent.documentId)
        val createdUri = try {
            DocumentsContract.createDocument(resolver, parentUri, Document.MIME_TYPE_DIR, name)
        } catch (e: Exception) {
            throw SafException("无法创建输出目录 $dirRel：${describe(e)}", e)
        } ?: throw SafException("文件提供方拒绝创建输出目录：$dirRel")
        val docId = try {
            DocumentsContract.getDocumentId(createdUri)
        } catch (e: Exception) {
            throw SafException("无法获取新目录的 documentId：$dirRel", e)
        }
        val actualName = queryDisplayName(createdUri) ?: name
        if (actualName != name) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw SafException("文件提供方将目录 $name 重命名为 $actualName，无法保持输出目录结构，已放弃写入")
        }
        parent.children[name] = Child(docId, name, Document.MIME_TYPE_DIR, true)
        val node = DirectoryNode(docId)
        directories[dirRel] = node
        return node
    }

    private fun writeDocument(uri: Uri, sourceFile: File, mode: String) {
        val output = resolver.openOutputStream(uri, mode)
            ?: throw IOException("openOutputStream(\"$mode\") 返回 null")
        output.use { out ->
            sourceFile.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            out.flush()
        }
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
            } else {
                null
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun enumerate(
        dirRel: String,
        dirDocId: String,
        depth: Int,
        shouldContinue: () -> Boolean,
    ) {
        if (!shouldContinue()) throw CancellationException("枚举输出目录已取消")
        if (depth > MAX_DEPTH) throw SafException("输出目录层级过深（超过 $MAX_DEPTH 层），已放弃")
        val node = DirectoryNode(dirDocId)
        directories[dirRel] = node
        val cursor = try {
            resolver.query(location.childrenUri(dirDocId), CHILD_PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw SafException("没有输出目录的访问权限，请让用户重新选择输出目录", e)
        } catch (e: Exception) {
            throw SafException("无法枚举输出目录：${describe(e)}", e)
        } ?: throw SafException("无法枚举输出目录（provider 返回空游标）")

        cursor.use { c ->
            val idCol = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
            if (idCol < 0 || nameCol < 0) {
                throw SafException("输出目录 provider 未返回必要的列")
            }
            while (c.moveToNext()) {
                if (!shouldContinue()) throw CancellationException("枚举输出目录已取消")
                val docId = if (c.isNull(idCol)) null else c.getString(idCol)
                val name = if (c.isNull(nameCol)) null else c.getString(nameCol)
                val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else ""
                if (docId.isNullOrEmpty() || name.isNullOrEmpty()) continue
                if (!FileNames.isSafeDisplayName(name)) continue
                val isDir = mime == Document.MIME_TYPE_DIR
                node.children[name] = Child(docId, name, mime, isDir)
                val rel = FileNames.join(dirRel, name)
                if (isDir) {
                    if (rel !in directories) enumerate(rel, docId, depth + 1, shouldContinue)
                } else {
                    existingNames.add(rel)
                }
            }
        }
    }

    private fun describe(e: Throwable): String =
        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    companion object {
        private const val MAX_DEPTH = 64
        private const val COPY_BUFFER_BYTES = 64 * 1024
        private val CHILD_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
        )

        /**
         * Opens and enumerates the output tree. Throws [SafException] when the tree cannot be
         * accessed/enumerated and [CancellationException] when [shouldContinue] turns false while
         * walking a large tree.
         */
        fun open(
            resolver: ContentResolver,
            treeUri: Uri,
            backupDir: File,
            inputs: List<Uri> = emptyList(),
            shouldContinue: () -> Boolean = { true },
        ): SafTreeSink {
            val location = TreeLocation(treeUri)
            val existing = LinkedHashSet<String>()
            val directories = LinkedHashMap<String, DirectoryNode>()
            // A plain document URI and a tree-grant URI may point to the same input.
            val inputIds = inputs.asSequence().filter { it.authority == treeUri.authority }
                .mapNotNull { runCatching { DocumentsContract.getDocumentId(it) }.getOrNull() }.toSet()
            val sink = SafTreeSink(resolver, location, existing, directories, backupDir, inputIds)
            sink.enumerate("", location.rootDocumentId, 0, shouldContinue)
            return sink
        }
    }
}
