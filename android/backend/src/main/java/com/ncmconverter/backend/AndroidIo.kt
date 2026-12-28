package com.ncmconverter.backend

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

private const val COPY_BUFFER_BYTES = 64 * 1024

/** Copies the content of [uri] into [target]; returns the number of bytes written. */
internal fun copyUriToFile(resolver: ContentResolver, uri: Uri, target: File): Long {
    target.parentFile?.mkdirs()
    val input = try {
        resolver.openInputStream(uri)
    } catch (e: Exception) {
        throw IOException("无法打开输入流（${describeThrowable(e)}）", e)
    } ?: throw IOException("无法打开输入流（provider 返回 null）")
    try {
        input.use { src ->
            target.outputStream().buffered(COPY_BUFFER_BYTES).use { dst ->
                src.copyTo(dst, COPY_BUFFER_BYTES)
            }
        }
    } catch (e: Exception) {
        runCatching { target.delete() }
        throw IOException(describeThrowable(e), e)
    }
    return target.length()
}

internal fun describeThrowable(t: Throwable): String =
    t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

/**
 * Stages one track into the cache: audio first (any failure aborts the track), then the paired
 * `.lrc` if requested and present (failure is reported as a note; conversion still runs).
 * The staged `.lrc` always shares directory + stem with the staged audio, which is where
 * `core.lyrics.read_lyrics` looks for it.
 */
internal class AndroidTrackStager(
    private val resolver: ContentResolver,
    private val byId: Map<String, SourceTrack>,
) : TrackStager {
    override fun stage(track: TrackInput, audioTarget: File, lyricTarget: File?): StageResult {
        val source = byId[track.id] ?: throw IOException("找不到源轨道：${track.displayName}")
        copyUriToFile(resolver, source.uri, audioTarget)
        if (lyricTarget != null && source.lyricUri != null) {
            try {
                copyUriToFile(resolver, source.lyricUri, lyricTarget)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                runCatching { lyricTarget.delete() }
                return StageResult(lyricError = "歌词文件暂存失败：${describeThrowable(t)}")
            }
        }
        return StageResult()
    }
}

/** File metadata read from an `OpenableColumns` query (or guessed from the URI). */
internal data class QueriedFile(
    val displayName: String,
    val sizeBytes: Long,
    val parentKey: String?,
)

internal fun guessDisplayName(uri: Uri): String? {
    val last = uri.lastPathSegment ?: return null
    val afterColon = last.substringAfterLast(':')
    val name = afterColon.substringAfterLast('/').trim()
    return name.takeIf { it.isNotEmpty() }
}

/** Tree grants and single-file grants can point at the very same provider document. */
internal fun documentKey(uri: Uri): String {
    val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
    return if (uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority != null && id != null) {
        DocumentsContract.buildDocumentUri(uri.authority, id).toString()
    } else {
        uri.normalizeScheme().toString()
    }
}

private fun parentDocumentKey(uri: Uri): String? {
    if (uri.scheme == ContentResolver.SCHEME_FILE) {
        return uri.path?.let { File(it).parent }?.let { "file:$it" }
    }
    val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
    // Some providers use opaque IDs. Only infer a parent for path-like IDs.
    val parent = when {
        '/' in id -> id.substringBeforeLast('/')
        ':' in id -> id.substringBefore(':') + ":"
        else -> return null
    }
    return "${uri.authority}|$parent"
}

internal fun queryOpenableFile(resolver: ContentResolver, uri: Uri): QueriedFile? {
    var displayName: String? = null
    var size = -1L
    var queried = false
    try {
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { c ->
            if (c.moveToFirst()) {
                queried = true
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                    val value = c.getLong(sizeIdx)
                    if (value >= 0) size = value
                }
            }
        }
    } catch (_: Exception) {
        // Unsupported query (e.g. some file:// URIs); fall through to the URI-based guess.
    }
    if (displayName.isNullOrBlank()) displayName = guessDisplayName(uri)
    if (displayName.isNullOrBlank()) return null
    // A URI that answered no query is only accepted if it can actually be opened; this keeps
    // stale/unauthorised grants out of the imported list instead of failing later at conversion.
    var readable = queried
    try {
        resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
            if (afd.length >= 0) size = afd.length
            readable = true
        }
    } catch (_: Exception) {
        // Size stays unknown (-1); the engine then relies on post-staging checks.
    }
    if (!readable) return null
    return QueriedFile(displayName, size, parentDocumentKey(uri))
}

private data class Entry(val uri: Uri, val file: QueriedFile)

/**
 * Imports URI grants into [SourceTrack]s. Nothing is copied to the cache: only metadata is read.
 * Supported audio extensions are `ncm`, `mp3` and `flac`; everything else is ignored. Adjacent
 * same-stem `.lrc` files are paired as [SourceTrack.lyricUri].
 */
internal class TrackImporter(private val resolver: ContentResolver) {
    private val tag = "NcmImport"

    /**
     * [uris] may contain audio files only, or audio files plus their adjacent `.lrc` files (needed
     * for lyric pairing). `.lrc` entries themselves never become tracks. Duplicate URIs are
     * returned once, in first-seen order.
     */
    suspend fun importFiles(uris: List<Uri>): List<SourceTrack> = withContext(Dispatchers.IO) {
        val entries = ArrayList<Entry>()
        for (uri in uris) {
            currentCoroutineContext().ensureActive()
            val file = queryOpenableFile(resolver, uri) ?: continue
            entries.add(Entry(uri, file))
        }
        val lyricEntries = entries.filter { FileNames.isLyricName(it.file.displayName) }
        val seen = HashSet<String>()
        val tracks = ArrayList<SourceTrack>()
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (!FileNames.isSupportedAudioName(entry.file.displayName)) continue
            val uriString = documentKey(entry.uri)
            if (!seen.add(uriString)) continue
            val lyric = pickLyric(entry, lyricEntries)
            tracks.add(
                SourceTrack(
                    id = FileNames.trackIdFor(uriString),
                    uri = entry.uri,
                    displayName = entry.file.displayName,
                    relativeDir = "",
                    sizeBytes = entry.file.sizeBytes,
                    lyricUri = lyric?.uri,
                )
            )
        }
        tracks
    }

    private fun pickLyric(audio: Entry, lyrics: List<Entry>): Entry? {
        if (lyrics.isEmpty()) return null
        val audioParent = audio.file.parentKey
        val candidates = lyrics.filter {
            it.uri.scheme == audio.uri.scheme && it.uri.authority == audio.uri.authority &&
                it.file.parentKey == audioParent
        }
        if (audioParent == null) {
            // Never guess between several same-stem lyrics with unknown parents.
            return candidates.distinctBy { documentKey(it.uri) }.singleOrNull {
                FileNames.stemOf(it.file.displayName).equals(FileNames.stemOf(audio.file.displayName), ignoreCase = true)
            }
        }
        val matchedName = FileNames.matchLrcByName(
            audio.file.displayName,
            candidates.map { it.file.displayName },
        ) ?: return null
        return candidates
            .filter { it.file.displayName == matchedName }
            .minByOrNull { it.uri.toString() }
    }

    /**
     * Recursively walks [treeUri], returning supported audio files sorted by (relativeDir,
     * displayName) with case-insensitive primary ordering. Adjacent same-stem `.lrc` files in the
     * same directory are paired. Unreadable sub-directories are skipped with a warning.
     */
    suspend fun importTree(treeUri: Uri): List<SourceTrack> = withContext(Dispatchers.IO) {
        val location = try {
            TreeLocation(treeUri)
        } catch (e: Exception) {
            Log.w(tag, "importTree: invalid tree URI $treeUri: ${e.message}")
            return@withContext emptyList()
        }
        val audios = ArrayList<TreeAudio>()
        val lyricsByDir = HashMap<String, MutableList<TreeLyric>>()
        val visited = HashSet<String>()

        suspend fun walk(dirRel: String, dirDocId: String, depth: Int) {
            currentCoroutineContext().ensureActive()
            if (depth > MAX_TREE_DEPTH) {
                Log.w(tag, "importTree: directory nesting deeper than $MAX_TREE_DEPTH, skipping $dirRel")
                return
            }
            if (!visited.add(dirDocId)) return
            val cursor = try {
                queryChildren(location.childrenUri(dirDocId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "importTree: cannot list '$dirRel': ${e.message}")
                return
            } ?: return
            cursor.use { c ->
                val idCol = c.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(Document.COLUMN_MIME_TYPE)
                val sizeCol = c.getColumnIndex(Document.COLUMN_SIZE)
                if (idCol < 0 || nameCol < 0) {
                    Log.w(tag, "importTree: provider returned an unexpected cursor for '$dirRel'")
                    return
                }
                while (c.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val docId = if (c.isNull(idCol)) null else c.getString(idCol)
                    val name = if (c.isNull(nameCol)) null else c.getString(nameCol)
                    val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else ""
                    if (docId.isNullOrEmpty() || name.isNullOrEmpty()) continue
                    if (!FileNames.isSafeDisplayName(name)) continue
                    if (mime == Document.MIME_TYPE_DIR) {
                        walk(FileNames.join(dirRel, name), docId, depth + 1)
                    } else {
                        val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else -1L
                        when {
                            FileNames.isSupportedAudioName(name) ->
                                audios.add(TreeAudio(dirRel, name, if (size >= 0) size else -1L, docId))
                            FileNames.isLyricName(name) ->
                                lyricsByDir.getOrPut(dirRel) { ArrayList() }.add(TreeLyric(dirRel, name, docId))
                        }
                    }
                }
            }
        }

        walk("", location.rootDocumentId, 0)

        val tracks = ArrayList<SourceTrack>(audios.size)
        for (audio in audios) {
            val lrcs = lyricsByDir[audio.dir].orEmpty()
            val matchedName = FileNames.matchLrcByName(audio.name, lrcs.map { it.name })
            val lyricDocId = matchedName?.let { name ->
                lrcs.filter { it.name == name }.minByOrNull { it.documentId }?.documentId
            }
            val audioUri = location.documentUri(audio.documentId)
            tracks.add(
                SourceTrack(
                    id = FileNames.trackIdFor(documentKey(audioUri)),
                    uri = audioUri,
                    displayName = audio.name,
                    relativeDir = audio.dir,
                    sizeBytes = audio.sizeBytes,
                    lyricUri = lyricDocId?.let { location.documentUri(it) },
                )
            )
        }
        tracks.sortWith(
            compareBy<SourceTrack>(
                { it.relativeDir.lowercase(Locale.ROOT) },
                { it.displayName.lowercase(Locale.ROOT) },
                { it.relativeDir },
                { it.displayName },
            )
        )
        tracks
    }

    private fun queryChildren(uri: Uri): Cursor? {
        val withSize = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
        )
        return try {
            resolver.query(uri, withSize, null, null, null)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            resolver.query(
                uri,
                arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE),
                null,
                null,
                null,
            )
        }
    }

    private data class TreeAudio(val dir: String, val name: String, val sizeBytes: Long, val documentId: String)
    private data class TreeLyric(val dir: String, val name: String, val documentId: String)

    companion object {
        private const val MAX_TREE_DEPTH = 64
    }
}
