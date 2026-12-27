package com.ncmconverter.backend

/**
 * The Python entry points defined by `android/backend/src/main/python/ncm_bridge.py`.
 * Transport / initialisation errors are allowed to propagate as exceptions; [ConversionEngine],
 * [TrackPreviewLoader] and [TitleSorter] catch them and turn them into failed results / fallback
 * previews / original order. Lyrics downloads ([LyricsDownloader]) catch them per phase and turn
 * them into [LyricsDownloadEvent.Failed] / per-song failures.
 */
internal interface NcmBridge {
    fun previewNcm(path: String, coverOut: String): String
    fun convert(requestJson: String): String

    /** Sorts titles with `core/title_sort.py`; [titlesJson] is a JSON array of strings. */
    fun sortTitleIndices(titlesJson: String): String

    /** Resolves a song / public playlist input into file names and skip flags. */
    fun lyricsPlan(requestJson: String): String

    /** Fetches one song's merged LRC text. */
    fun lyricsFetch(songId: Long): String
}
