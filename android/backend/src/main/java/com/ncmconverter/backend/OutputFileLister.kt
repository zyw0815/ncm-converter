package com.ncmconverter.backend

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Lists all files inside a SAF tree (or a single document URI that points at a folder).
 *
 * Returns `/`-separated paths relative to the tree root, sorted, files only (directories are
 * descended into but not listed). Every failure is thrown as a [SafException] with a readable
 * Chinese message (lost grant, provider error, malformed cursor, ...).
 */
internal object OutputFileLister {
    private const val MAX_DEPTH = 64

    /**
     * Suspending entry point: checks for cancellation between cursor rows and directories.
     * Throws [SafException] on failure and [CancellationException] when cancelled.
     */
    suspend fun list(resolver: ContentResolver, treeUri: Uri): List<String> {
        val location = TreeLocation(treeUri)
        val visited = HashSet<String>()
        val files = ArrayList<String>()

        suspend fun walk(dirRel: String, dirDocId: String, depth: Int) {
            currentCoroutineContext().ensureActive()
            if (depth > MAX_DEPTH) {
                throw SafException("输出目录层级过深（超过 $MAX_DEPTH 层），无法列出文件")
            }
            if (!visited.add(dirDocId)) return
            val cursor = try {
                resolver.query(
                    location.childrenUri(dirDocId),
                    PROJECTION,
                    null,
                    null,
                    null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                throw SafException("没有输出目录的访问权限，请重新选择输出目录", e)
            } catch (e: Exception) {
                throw SafException("无法读取输出目录：${describe(e)}", e)
            } ?: throw SafException("无法读取输出目录（provider 返回空游标）")

            cursor.use { c ->
                val idCol = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
                if (idCol < 0 || nameCol < 0 || mimeCol < 0) {
                    throw SafException("输出目录 provider 未返回必要的列")
                }
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val docId = if (c.isNull(idCol)) null else c.getString(idCol)
                    val name = if (c.isNull(nameCol)) null else c.getString(nameCol)
                    val mime = if (c.isNull(mimeCol)) "" else c.getString(mimeCol)
                    if (docId.isNullOrEmpty() || name.isNullOrEmpty()) continue
                    if (!FileNames.isSafeDisplayName(name)) continue
                    val rel = FileNames.join(dirRel, name)
                    if (mime == Document.MIME_TYPE_DIR) {
                        walk(rel, docId, depth + 1)
                    } else {
                        files.add(rel)
                    }
                }
            }
        }

        walk("", location.rootDocumentId, 0)
        files.sort()
        return files
    }

    private fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private val PROJECTION = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
    )
}
