package com.ncmconverter.backend

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Decodes cover art bytes, downscaling to at most [maxDimension] px on the longest edge and
 * re-encoding as JPEG. Returns the raw bytes when the image can't be decoded (if small enough),
 * or `null` when there is no usable cover. Never throws.
 */
internal class CoverProcessor(
    private val maxDimension: Int = 512,
    private val jpegQuality: Int = 85,
) {
    fun process(raw: ByteArray?): ByteArray? {
        if (raw == null || raw.isEmpty()) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return raw.takeIf { it.size <= MAX_UNDECODED_BYTES }
            }
            var sample = 1
            while (bounds.outWidth / sample > maxDimension || bounds.outHeight / sample > maxDimension) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
                ?: return raw.takeIf { it.size <= MAX_UNDECODED_BYTES }
            val longest = maxOf(decoded.width, decoded.height)
            val scaled = if (longest > maxDimension) {
                val ratio = maxDimension.toFloat() / longest.toFloat()
                val width = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val height = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, width, height, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }
            try {
                val out = ByteArrayOutputStream()
                if (scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) out.toByteArray() else null
            } finally {
                if (!scaled.isRecycled) scaled.recycle()
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(TAG, "cover processing failed: ${t.message}", t)
            raw.takeIf { it.size <= MAX_UNDECODED_BYTES }
        }
    }

    companion object {
        private const val TAG = "NcmCover"
        private const val MAX_UNDECODED_BYTES = 8 * 1024 * 1024
    }
}

/**
 * Produces [TrackPreview]s:
 *  - NCM: reads only an incrementally growing header prefix from the source URI into a temp file
 *    and delegates to `ncm_bridge.preview_ncm`, looping on `need_more.required` until the header
 *    is complete (never reads or decrypts audio).
 *  - MP3/FLAC: `MediaMetadataRetriever`, falling back to file name + extension on any failure.
 *  - Any error (corrupt/truncated NCM, IO error, missing Python, ...) falls back to a filename
 *    based preview instead of throwing; the failure is logged.
 */
internal class TrackPreviewLoader(
    private val context: Context,
    private val bridge: NcmBridge,
    private val cacheRoot: File,
    private val coverProcessor: CoverProcessor = CoverProcessor(),
) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val tag = "NcmPreview"

    suspend fun load(track: SourceTrack): TrackPreview = withContext(Dispatchers.IO) {
        val ext = FileNames.supportedAudioExtension(track.displayName)
            ?: FileNames.extensionOf(track.displayName)
        try {
            when (ext) {
                "ncm" -> loadNcm(track)
                "mp3", "flac" -> loadWithRetriever(track, ext)
                else -> fallback(track, ext.ifEmpty { "?" })
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(tag, "preview failed for ${track.displayName}: ${t.message}", t)
            fallback(track, if (ext == "ncm") "?" else ext.ifEmpty { "?" })
        }
    }

    private fun loadNcm(track: SourceTrack): TrackPreview {
        val tmpDir = File(cacheRoot, "$PREVIEW_PREFIX${UUID.randomUUID()}")
        val prefixFile = File(tmpDir, "header.ncm")
        val coverOut = File(tmpDir, "cover.bin")
        try {
            if (!tmpDir.mkdirs()) return fallback(track, "?")
            val knownSize = resolveSourceSize(track)
            val input = try {
                resolver.openInputStream(track.uri)
            } catch (e: Exception) {
                Log.w(tag, "cannot open ${track.displayName}: ${e.message}", e)
                null
            } ?: return fallback(track, "?")
            input.use { stream ->
                prefixFile.outputStream().use { out ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var written = 0L
                    var target = INITIAL_PREFIX_BYTES
                    var eof = false
                    var iterations = 0
                    while (true) {
                        iterations++
                        if (iterations > MAX_PREVIEW_ITERATIONS) {
                            Log.w(tag, "preview gave up after $iterations iterations for ${track.displayName}")
                            return fallback(track, "?")
                        }
                        // Grow the local prefix file to `target` bytes (or until the source ends).
                        while (written < target) {
                            val want = minOf(buffer.size.toLong(), target - written).toInt()
                            val read = stream.read(buffer, 0, want)
                            if (read < 0) {
                                eof = true
                                break
                            }
                            if (read == 0) continue
                            out.write(buffer, 0, read)
                            written += read
                        }
                        out.flush()

                        val json = try {
                            bridge.previewNcm(prefixFile.absolutePath, coverOut.absolutePath)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            Log.w(tag, "preview_ncm call failed: ${t.message}", t)
                            return fallback(track, "?")
                        }
                        when (val parsed = BridgeProtocol.parsePreview(json)) {
                            is BridgePreviewResult.Ok -> {
                                return TrackPreview(
                                    trackId = track.id,
                                    title = parsed.title.ifBlank { FileNames.stemOf(track.displayName) },
                                    sortTitle = parsed.title.trim().ifEmpty { track.filenameSortTitle },
                                    artists = parsed.artists,
                                    album = parsed.album,
                                    format = parsed.format.ifBlank { "?" },
                                    cover = readCover(parsed.coverPath),
                                )
                            }
                            is BridgePreviewResult.NeedMore -> {
                                val required = parsed.required
                                if (required <= written) {
                                    // The bridge wants no more bytes than the prefix already has;
                                    // retrying would loop forever. Treat as a corrupt header.
                                    Log.w(tag, "preview_ncm need_more without progress: required=$required written=$written")
                                    return fallback(track, "?")
                                }
                                if (required > MAX_HEADER_BYTES) {
                                    Log.w(tag, "preview_ncm required=$required exceeds header cap")
                                    return fallback(track, "?")
                                }
                                if (knownSize > 0 && required > knownSize) {
                                    Log.w(tag, "preview_ncm required=$required > source size=$knownSize (truncated NCM)")
                                    return fallback(track, "?")
                                }
                                if (eof) {
                                    // The source ended before the requested header size: truncated.
                                    Log.w(tag, "preview_ncm required=$required but source ended at $written")
                                    return fallback(track, "?")
                                }
                                target = required
                            }
                            is BridgePreviewResult.Error -> {
                                Log.w(tag, "preview_ncm error for ${track.displayName}: ${parsed.reason}")
                                return fallback(track, "?")
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(tag, "NCM preview failed for ${track.displayName}: ${t.message}", t)
            return fallback(track, "?")
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    private fun loadWithRetriever(track: SourceTrack, ext: String): TrackPreview {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, track.uri)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim().orEmpty()
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim().orEmpty()
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim().orEmpty()
            val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.trim().orEmpty()
            val format = when {
                mime.contains("flac", ignoreCase = true) -> "flac"
                mime.contains("mpeg", ignoreCase = true) || mime.contains("mp3", ignoreCase = true) -> "mp3"
                else -> ext.ifEmpty { "?" }
            }
            val coverRaw: ByteArray? = try {
                retriever.embeddedPicture
            } catch (_: Exception) {
                null
            }
            TrackPreview(
                trackId = track.id,
                title = title.ifEmpty { FileNames.stemOf(track.displayName) },
                sortTitle = title.ifEmpty { track.filenameSortTitle },
                artists = if (artist.isEmpty()) emptyList() else listOf(artist),
                album = album,
                format = format,
                cover = coverProcessor.process(coverRaw),
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(tag, "MediaMetadataRetriever preview failed for ${track.displayName}: ${t.message}", t)
            fallback(track, ext.ifEmpty { "?" })
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun resolveSourceSize(track: SourceTrack): Long {
        if (track.sizeBytes > 0) return track.sizeBytes
        return try {
            resolver.openAssetFileDescriptor(track.uri, "r")?.use { afd ->
                if (afd.length >= 0) afd.length else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun readCover(coverPath: String): ByteArray? {
        if (coverPath.isBlank()) return null
        val file = File(coverPath)
        if (!file.isFile) return null
        val raw = try {
            if (file.length() > MAX_COVER_READ_BYTES) return null
            file.readBytes()
        } catch (e: Exception) {
            Log.w(tag, "cannot read cover: ${e.message}", e)
            return null
        }
        return coverProcessor.process(raw)
    }

    private fun fallback(track: SourceTrack, format: String): TrackPreview = TrackPreview(
        trackId = track.id,
        title = FileNames.stemOf(track.displayName).ifBlank { track.displayName },
        sortTitle = track.filenameSortTitle,
        artists = emptyList(),
        album = "",
        format = format,
        cover = null,
    )

    companion object {
        private const val INITIAL_PREFIX_BYTES = 256L
        private const val MAX_HEADER_BYTES = 48L * 1024 * 1024
        private const val MAX_PREVIEW_ITERATIONS = 128
        private const val MAX_COVER_READ_BYTES = 33L * 1024 * 1024
        private const val COPY_BUFFER_BYTES = 64 * 1024
        internal const val PREVIEW_PREFIX = "preview-"
    }
}
