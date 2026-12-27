package com.ncmconverter.backend

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * Deletes the source audio (and its paired `.lrc`) of one track after a successful conversion.
 * Returns `null` on success or a readable failure description. Used only by
 * [ConversionOptions.deleteSource].
 */
internal fun interface SourceDeleter {
    fun delete(track: TrackInput): String?
}

/**
 * [SourceDeleter] backed by [ContentResolver]. SAF documents (the normal case for imported files)
 * are removed with [DocumentsContract.deleteDocument]; other content URIs fall back to
 * [ContentResolver.delete]; `file://` URIs delete the underlying file.
 *
 * Deletion can be refused by the provider (no `FLAG_SUPPORTS_DELETE`, read-only grant, write-once
 * media, ...). Such failures are reported as readable reasons; nothing is silently ignored.
 */
internal class AndroidSourceDeleter(
    private val resolver: ContentResolver,
    private val byId: Map<String, SourceTrack>,
) : SourceDeleter {

    override fun delete(track: TrackInput): String? {
        val source = byId[track.id] ?: return "找不到源文件记录（${track.displayName}）"
        val failures = ArrayList<String>()
        deleteUri(source.uri)?.let { failures.add("源音频 ${source.displayName}：$it") }
        source.lyricUri?.let { lyricUri ->
            val lyricName = guessDisplayName(lyricUri)
                ?: (FileNames.stemOf(source.displayName) + ".lrc")
            deleteUri(lyricUri)?.let { failures.add("配对歌词 $lyricName：$it") }
        }
        if (failures.isEmpty()) return null
        return failures.joinToString("；")
    }

    /** Returns `null` when the document/file is gone afterwards, or a readable failure reason. */
    private fun deleteUri(uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val path = uri.path ?: return "无效的文件 URI：$uri"
            val file = File(path)
            if (!file.exists()) return "文件已不存在：${file.name}"
            return try {
                if (file.delete()) null else "无法删除文件：${file.name}"
            } catch (e: Exception) {
                "无法删除文件 ${file.name}：${describe(e)}"
            }
        }
        val documentError = try {
            DocumentsContract.deleteDocument(resolver, uri)
            null
        } catch (e: Exception) {
            describe(e)
        }
        if (documentError == null) return null
        val resolverError = try {
            val rows = resolver.delete(uri, null, null)
            if (rows > 0) null else "文件提供方未删除任何文件"
        } catch (e: Exception) {
            describe(e)
        }
        if (resolverError == null) return null
        return if (documentError == resolverError) {
            "无法删除：$documentError"
        } else {
            "无法删除：$documentError；$resolverError"
        }
    }

    private fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
}
