package com.ncmconverter.backend

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.IOException

/** A destination/platform problem that should be shown to the user as a readable reason. */
internal class LyricsDestinationException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * [LyricsSink] writing standalone `.lrc` downloads into `<selected tree>/LRC/` through the Storage
 * Access Framework (no storage permission, API 26+).
 *
 * Why SAF instead of MediaStore: on Android 11+ `MediaStore.Files` refuses non-media files outside
 * `Download`/`Documents` (`Primary directory Music not allowed ... allowed directories are
 * [Download, Documents]`), and `Download/LRC` + `text/plain` silently renames `x.lrc` to
 * `x.lrc.txt` (verified on API 36). The user therefore grants a folder once via
 * `ACTION_OPEN_DOCUMENT_TREE`; the request convention is the **parent** folder (`Music`), and the
 * backend creates/uses an `LRC` sub-folder. If the user picked the `LRC` folder itself (the selected
 * tree root's display name is `LRC`, case-insensitive) files are written directly into it.
 *
 * Writes are atomic from the user's point of view: `DocumentsContract.createDocument` + write; any
 * failure deletes the just-created document. A document whose display name already exists is
 * reported as [LyricsWriteResult.Skipped] (the bridge's plan normally catches this first). The MIME
 * type is `application/octet-stream` so providers keep the exact `.lrc` file name instead of
 * appending `.txt`. Every failure surfaces as a readable [LyricsDestinationException] reason.
 */
internal class SafLyricsSink(
    private val resolver: ContentResolver,
    treeUri: Uri,
) : LyricsSink {

    private val location: TreeLocation = try {
        TreeLocation(treeUri)
    } catch (e: SafException) {
        throw LyricsDestinationException(e.message ?: "歌词下载目录 URI 无效", e)
    }

    private data class TargetDir(val documentId: String, val name: String)

    private data class Child(val documentId: String, val name: String, val isDirectory: Boolean)

    override fun existingNames(): List<String> {
        val dir = findLyricsDir() ?: return emptyList()
        val children = listChildren(dir.documentId, "歌词目录（${dir.name}）")
        return children.filter { !it.isDirectory }.map { it.name }
    }

    override fun write(fileName: String, content: String): LyricsWriteResult {
        val dir = try {
            resolveOrCreateLyricsDir()
        } catch (e: LyricsDestinationException) {
            return LyricsWriteResult.Failed(e.message ?: "歌词下载目录不可用")
        }
        val children = try {
            listChildren(dir.documentId, "歌词目录（${dir.name}）")
        } catch (e: LyricsDestinationException) {
            return LyricsWriteResult.Failed(e.message ?: "无法读取歌词目录")
        }
        // Re-check right before creating: the plan's skip decision comes from an earlier snapshot.
        if (children.any { !it.isDirectory && it.name == fileName }) {
            return LyricsWriteResult.Skipped("已存在，跳过")
        }
        if (children.any { it.isDirectory && it.name == fileName }) {
            return LyricsWriteResult.Failed("目标位置已有同名文件夹：$fileName")
        }
        val parentUri = location.documentUri(dir.documentId)
        val createdUri: Uri = try {
            DocumentsContract.createDocument(resolver, parentUri, LYRICS_MIME, fileName)
        } catch (e: Exception) {
            // A concurrent writer may have created the exact file; report it as existing.
            val again = runCatching { listChildren(dir.documentId, "歌词目录") }.getOrNull()
            if (again?.any { !it.isDirectory && it.name == fileName } == true) {
                return LyricsWriteResult.Skipped("已存在，跳过")
            }
            return LyricsWriteResult.Failed("无法创建歌词文件：${describe(e)}")
        } ?: return LyricsWriteResult.Failed("无法创建歌词文件（provider 返回空 URI）")

        val actualName = queryDisplayName(createdUri) ?: fileName
        if (actualName != fileName) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            return if (looksAutoRenamed(fileName, actualName)) {
                LyricsWriteResult.Skipped("已存在，跳过")
            } else {
                LyricsWriteResult.Failed(
                    "文件提供方将歌词文件重命名为 $actualName，已放弃写入（期望 $fileName）"
                )
            }
        }

        try {
            val output = resolver.openOutputStream(createdUri, "w")
                ?: throw IOException("openOutputStream 返回 null")
            output.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            return LyricsWriteResult.Saved(createdUri.toString())
        } catch (e: Exception) {
            val deleted = runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
                .getOrDefault(false)
            return LyricsWriteResult.Failed(
                "写入歌词文件失败：${describe(e)}" + if (deleted) "（已清理未完成的文件）" else "（清理未完成）"
            )
        }
    }

    /** Locates the `<tree>/LRC` folder (or the tree root itself when the user picked `LRC`). */
    private fun findLyricsDir(): TargetDir? {
        val rootName = queryDisplayName(location.documentUri(location.rootDocumentId))
        if (rootName != null && rootName.equals(LRC_DIR_NAME, ignoreCase = true)) {
            return TargetDir(location.rootDocumentId, rootName)
        }
        val children = listChildren(location.rootDocumentId, "所选歌词下载目录")
        val lrc = children.firstOrNull { it.name.equals(LRC_DIR_NAME, ignoreCase = true) && it.isDirectory }
            ?: return null
        return TargetDir(lrc.documentId, lrc.name)
    }

    /** Finds or creates the `LRC` sub-folder. */
    private fun resolveOrCreateLyricsDir(): TargetDir {
        val rootName = queryDisplayName(location.documentUri(location.rootDocumentId))
        if (rootName != null && rootName.equals(LRC_DIR_NAME, ignoreCase = true)) {
            return TargetDir(location.rootDocumentId, rootName)
        }
        val children = listChildren(location.rootDocumentId, "所选歌词下载目录")
        val existing = children.firstOrNull { it.name.equals(LRC_DIR_NAME, ignoreCase = true) }
        if (existing != null) {
            if (!existing.isDirectory) {
                throw LyricsDestinationException(
                    "所选目录下已有同名文件 ${existing.name}，无法创建歌词文件夹 $LRC_DIR_NAME"
                )
            }
            return TargetDir(existing.documentId, existing.name)
        }
        val rootUri = location.documentUri(location.rootDocumentId)
        val createdUri: Uri = try {
            DocumentsContract.createDocument(resolver, rootUri, Document.MIME_TYPE_DIR, LRC_DIR_NAME)
        } catch (e: SecurityException) {
            throw LyricsDestinationException("没有歌词下载目录的访问权限，请重新选择 Music 文件夹", e)
        } catch (e: Exception) {
            val again = runCatching { listChildren(location.rootDocumentId, "所选歌词下载目录") }.getOrNull()
            val dir = again?.firstOrNull { it.name.equals(LRC_DIR_NAME, ignoreCase = true) && it.isDirectory }
            if (dir != null) return TargetDir(dir.documentId, dir.name)
            throw LyricsDestinationException("无法创建歌词目录（$LRC_DIR_NAME）：${describe(e)}", e)
        } ?: throw LyricsDestinationException("无法创建歌词目录（$LRC_DIR_NAME）：provider 返回空 URI")

        val docId = try {
            DocumentsContract.getDocumentId(createdUri)
        } catch (e: Exception) {
            throw LyricsDestinationException("无法创建歌词目录（$LRC_DIR_NAME）：${describe(e)}", e)
        }
        val actualName = queryDisplayName(createdUri) ?: LRC_DIR_NAME
        if (!actualName.equals(LRC_DIR_NAME, ignoreCase = true)) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw LyricsDestinationException(
                "文件提供方将歌词目录重命名为 $actualName，无法按 $LRC_DIR_NAME 文件夹保存"
            )
        }
        return TargetDir(docId, actualName)
    }

    private fun listChildren(dirDocId: String, label: String): List<Child> {
        val out = ArrayList<Child>()
        val cursor = try {
            resolver.query(location.childrenUri(dirDocId), PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            throw LyricsDestinationException("没有歌词下载目录的访问权限，请重新选择 Music 文件夹", e)
        } catch (e: Exception) {
            throw LyricsDestinationException("无法读取${label}：${describe(e)}", e)
        } ?: throw LyricsDestinationException("无法读取${label}：provider 返回空游标")
        try {
            cursor.use { c ->
                val idCol = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
                if (idCol < 0 || nameCol < 0 || mimeCol < 0) {
                    throw LyricsDestinationException("${label} provider 未返回必要的列")
                }
                while (c.moveToNext()) {
                    if (c.isNull(idCol) || c.isNull(nameCol)) continue
                    val id = c.getString(idCol)
                    val name = c.getString(nameCol)
                    if (id.isNullOrEmpty() || name.isNullOrEmpty()) continue
                    val mime = if (c.isNull(mimeCol)) "" else c.getString(mimeCol)
                    out.add(Child(id, name, mime == Document.MIME_TYPE_DIR))
                }
            }
        } catch (e: LyricsDestinationException) {
            throw e
        } catch (e: SecurityException) {
            throw LyricsDestinationException("没有歌词下载目录的访问权限，请重新选择 Music 文件夹", e)
        } catch (e: Exception) {
            throw LyricsDestinationException("无法读取${label}：${describe(e)}", e)
        }
        return out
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

    /** Recognises provider auto-renames such as `name (1).lrc` (duplicate name race). */
    private fun looksAutoRenamed(requested: String, actual: String): Boolean {
        val stem = FileNames.stemOf(requested)
        val ext = FileNames.extensionOf(requested).let { if (it.isEmpty()) "" else ".$it" }
        val pattern = Regex("^" + Regex.escape(stem) + " \\(\\d+\\)" + Regex.escape(ext) + "$")
        return pattern.matches(actual)
    }

    private fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    internal companion object {
        const val LRC_DIR_NAME = "LRC"

        /**
         * Generic binary MIME: providers keep the exact `.lrc` display name (a `text/plain` MIME
         * makes ExternalStorageProvider append `.txt`). Same value the audio-output sidecar uses.
         */
        const val LYRICS_MIME = FileNames.MIME_LYRICS

        private val PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
        )
    }
}
