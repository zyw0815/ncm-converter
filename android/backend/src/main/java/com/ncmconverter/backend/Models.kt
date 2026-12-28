package com.ncmconverter.backend

import android.net.Uri

/**
 * A source audio file handed to the backend.
 *
 * Instances are produced by [NcmBackend.importFiles] / [NcmBackend.importTree], but callers may
 * also build them manually from any readable `content://` (or `file://`) URI.
 *
 * @property id stable opaque identifier derived from [uri] (SHA-256 hex). Used to correlate
 *   [TrackPreview] and events with the original track.
 * @property uri readable URI of the audio file (`.ncm`, `.mp3` or `.flac`).
 * @property displayName file name as reported by the provider (e.g. `Song.ncm`). Used for the
 *   staged input name and as the fallback title when tags are missing.
 * @property relativeDir directory path relative to the imported tree root, `/` separated, `""` for
 *   the root (or for tracks from [NcmBackend.importFiles]). Only used when
 *   [ConversionOptions.keepDirectoryStructure] is enabled.
 * @property sizeBytes file size when known, or `-1` when the provider does not report it.
 * @property lyricUri paired adjacent `.lrc` URI when one was found at import time.
 */
data class SourceTrack(
    val id: String,
    val uri: Uri,
    val displayName: String,
    val relativeDir: String = "",
    val sizeBytes: Long = -1L,
    val lyricUri: Uri? = null,
) {
    val filenameSortTitle: String get() = FileNames.filenameSortTitle(displayName)
}

/**
 * Preview metadata for a track. Never contains audio samples.
 *
 * [cover] holds image bytes: the cover re-encoded as JPEG downscaled to at most 512 px on its
 * longest edge (or the raw bytes when decoding is not possible); `null` when there is no cover.
 */
data class TrackPreview(
    val trackId: String,
    val title: String,
    val artists: List<String>,
    val album: String,
    val format: String,
    val cover: ByteArray? = null,
    /** Sort separately from the display title when metadata is missing. */
    val sortTitle: String = title,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrackPreview) return false
        return trackId == other.trackId &&
            title == other.title &&
            sortTitle == other.sortTitle &&
            artists == other.artists &&
            album == other.album &&
            format == other.format &&
            cover.contentEquals(other.cover)
    }

    override fun hashCode(): Int {
        var result = trackId.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + sortTitle.hashCode()
        result = 31 * result + artists.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + (cover?.contentHashCode() ?: 0)
        return result
    }
}

/** What to do when the final output name is already taken in the output tree. */
enum class ConflictPolicy {
    /** Replace pre-existing documents, but number collisions within the same queue. */
    OVERWRITE,

    /** Pick the next free name (`song.flac` -> `song (1).flac`), matching desktop behaviour. */
    RENAME,

    /** Do not produce output; the track finishes as [TrackStatus.SKIPPED]. */
    SKIP,
}

/** Where lyrics go when [ConversionOptions.embedLyrics] is enabled. */
enum class LyricsMode {
    /** Write lyrics into the audio tags (ID3 USLT / FLAC LYRICS). */
    EMBED,

    /** Write a sibling `.lrc` file next to the audio file. */
    SIDECAR,
}

/** Result status of one track; mirrors the Python `ConvertResult.status` values. */
enum class TrackStatus {
    OK,
    PARTIAL,
    SKIPPED,
    FAILED;

    companion object {
        /** Maps the Python `ConvertResult.status` string, or returns `null` for unknown values. */
        fun fromBridge(raw: String): TrackStatus? = when (raw.trim().lowercase()) {
            "ok" -> OK
            "partial" -> PARTIAL
            "skipped" -> SKIPPED
            "failed" -> FAILED
            else -> null
        }
    }
}

/**
 * Options controlling one conversion run.
 *
 * @property template naming template in desktop syntax (`{歌手}`, `{标题}`, `{专辑}`; `/` creates
 *   sub-directories). Defaults to `{歌手} - {标题}`.
 * @property conflictPolicy Android defaults to [ConflictPolicy.RENAME].
 * @property keepDirectoryStructure when `true`, [SourceTrack.relativeDir] is prepended to the
 *   output path (sanitized: leading `/`, `.` and `..` components are dropped).
 * @property embedLyrics whether lyrics should be written at all (local paired `.lrc`, or online
 *   lookup when the NCM metadata has a `musicId`). Disable to avoid any network access.
 * @property lyricsMode EMBED or SIDECAR; only meaningful when [embedLyrics] is `true`.
 * @property toWav decode the audio (NCM/MP3/FLAC) to a real PCM WAV file on-device instead of
 *   exporting FLAC/MP3. The output extension is always `.wav`, naming/conflicts/templates are
 *   resolved against the `.wav` target (and its `.lrc` sibling), lyrics are forced to a sidecar
 *   `.lrc` (never embedded) and no tags/cover are embedded. Audio formats other than FLAC/MP3, or
 *   decoding failures, produce [TrackStatus.FAILED] without leaving a broken file.
 * @property deleteSource when `true`, delete the source audio document and its paired
 *   [SourceTrack.lyricUri] after a track finishes as [TrackStatus.OK]. Tracks that end as
 *   [TrackStatus.PARTIAL], [TrackStatus.SKIPPED] or [TrackStatus.FAILED] keep their source. A
 *   deletion failure downgrades the result to [TrackStatus.PARTIAL] with a reason containing
 *   `原文件删除失败：…`. On success the OK reason gets an informational note:
 *   `已删除原文件及同名 LRC` (or `已删除原文件` when there was no paired lyric).
 */
data class ConversionOptions(
    val template: String = DEFAULT_TEMPLATE,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
    val keepDirectoryStructure: Boolean = true,
    val embedLyrics: Boolean = true,
    val lyricsMode: LyricsMode = LyricsMode.EMBED,
    val toWav: Boolean = false,
    val deleteSource: Boolean = false,
) {
    companion object {
        const val DEFAULT_TEMPLATE = "{歌手} - {标题}"
    }
}

/**
 * One conversion run.
 *
 * @property tracks tracks to convert, in order.
 * @property outputTreeUri a tree URI obtained from `ACTION_OPEN_DOCUMENT_TREE` (or an equivalent
 *   provider tree grant). The backend never asks for storage permissions.
 */
data class ConversionRequest(
    val tracks: List<SourceTrack>,
    val outputTreeUri: Uri,
    val options: ConversionOptions = ConversionOptions(),
    /** Earlier results in this queue and tree, protected across stop/resume and retries. */
    val reservedOutputs: Set<String> = emptySet(),
    /** Other queue entries that still need their inputs, e.g. when retrying just one failure. */
    val retainedSources: List<SourceTrack> = emptyList(),
)

/**
 * Events emitted by [NcmBackend.convert], in this order:
 * `Started`, then for each processed track `TrackStarted` + `TrackFinished`, then `Completed`.
 *
 * Indices are 0-based. Tracks that are not processed because the collecting coroutine was
 * cancelled do not emit events; `total` always equals `ConversionRequest.tracks.size`.
 */
sealed class ConversionEvent {
    data class Started(val total: Int) : ConversionEvent()

    data class TrackStarted(val index: Int, val total: Int, val track: SourceTrack) : ConversionEvent()

    data class TrackFinished(val index: Int, val result: TrackResult) : ConversionEvent()

    data class Completed(val summary: ConversionSummary) : ConversionEvent()
}

/**
 * Outcome of a single track. Business failures never throw: they are reported as
 * [TrackStatus.FAILED] (or [TrackStatus.PARTIAL] when the audio was written but lyrics failed).
 *
 * [outputUri], [outputRelativePath] and [outputDisplayName] are only set when an audio document
 * was actually committed to the output tree. When a sidecar `.lrc` was written, its path is the
 * audio path with the extension replaced by `.lrc`, in the same directory.
 */
data class TrackResult(
    val track: SourceTrack,
    val status: TrackStatus,
    val reason: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val format: String = "",
    val special: Boolean = false,
    val outputUri: Uri? = null,
    val outputRelativePath: String? = null,
    val outputDisplayName: String? = null,
)

/**
 * Totals for one conversion run.
 *
 * [total] is the number of tracks in the request, while `succeeded + partial + skipped + failed`
 * is the number of tracks that actually finished (less than [total] when [cancelled] is `true`).
 */
data class ConversionSummary(
    val total: Int,
    val succeeded: Int,
    val partial: Int,
    val skipped: Int,
    val failed: Int,
    val cancelled: Boolean,
)
