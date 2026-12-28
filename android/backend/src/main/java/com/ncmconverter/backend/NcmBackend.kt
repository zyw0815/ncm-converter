package com.ncmconverter.backend

import android.content.Context
import android.net.Uri
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Entry point of the Android backend library.
 *
 * The host app is responsible for picking files / an output directory (SAF), keeping the URI
 * grants and asking for `INTERNET` in its own manifest if online lyrics should work. This library
 * declares no permissions and contains no UI.
 *
 * Threading:
 *  - [importFiles], [importTree] and [preview] are `suspend` and run on `Dispatchers.IO`.
 *  - [convert] returns a cold [Flow]; each collection runs on `Dispatchers.IO` and is serialized
 *    with a [Mutex] shared by this backend instance (one conversion at a time).
 *  - [sortTitleIndices] and [listOutputFiles] are `suspend` and run on `Dispatchers.IO`.
 *  - [downloadLyrics] returns a cold [Flow] that runs on `Dispatchers.IO`.
 *
 * All conversion business errors are reported through [TrackResult.status] / [TrackResult.reason];
 * `convert` never throws them. [preview] never throws for bad input: it falls back to filename
 * based metadata with `format = "?"` (NCM) or the file extension (MP3/FLAC) and logs the failure.
 * [sortTitleIndices] falls back to the original order on bridge/Python errors. [listOutputFiles]
 * throws a readable exception when the tree cannot be read. [downloadLyrics] reports business
 * failures through [LyricsDownloadEvent.Failed] and never throws them.
 */
class NcmBackend internal constructor(context: Context, private val bridge: NcmBridge) {

    private val appContext: Context = context.applicationContext ?: context
    private val resolver = appContext.contentResolver
    private val mutex = Mutex()
    private val cacheRoot = File(appContext.cacheDir, CACHE_DIR_NAME)
    private val importer = TrackImporter(resolver)
    private val previewLoader = TrackPreviewLoader(appContext, bridge, cacheRoot)
    private val queueLoader = TrackPreviewLoader(appContext, bridge, cacheRoot, CoverProcessor(maxDimension = 256))

    /**
     * Filters [uris] to `.ncm` / `.mp3` / `.flac` and returns them as tracks in first-seen order.
     * `.lrc` URIs included in [uris] are not returned as tracks but are paired to adjacent
     * same-stem audio files. Unsupported URIs are ignored; nothing is copied to the cache.
     */
    suspend fun importFiles(uris: List<Uri>): List<SourceTrack> = importer.importFiles(uris)

    /**
     * Recursively enumerates the SAF tree, returning supported audio files sorted by relative
     * directory and display name. Each track's [SourceTrack.relativeDir] is the `/`-separated
     * directory path inside the tree (`""` for the root), and adjacent same-stem `.lrc` files are
     * paired. Unsupported files are ignored; nothing is copied to the cache.
     */
    suspend fun importTree(treeUri: Uri): List<SourceTrack> = importer.importTree(treeUri)

    /**
     * Reads preview metadata without touching audio samples:
     *  - NCM: only an incrementally growing header prefix is read from the SAF URI and handed to
     *    the Python bridge (looping on `need_more.required`); audio is never read or decrypted.
     *  - MP3/FLAC: [android.media.MediaMetadataRetriever] on the URI, with filename/extension
     *    fallback when tags are missing or extraction fails.
     *
     * Failures (corrupt/truncated NCM, unreadable URI, missing Python, ...) are logged and turned
     * into a filename-based fallback preview; this function does not throw business errors.
     */
    suspend fun preview(track: SourceTrack): TrackPreview = previewLoader.load(track)

    /** Keep only a small encoded image per row. Never retain a large undecodable raw cover. */
    suspend fun queuePreview(track: SourceTrack): TrackPreview {
        val preview = queueLoader.load(track)
        return if ((preview.cover?.size ?: 0) > 128 * 1024) preview.copy(cover = null) else preview
    }

    /**
     * Sorts [titles] with the desktop ordering rules (`core/title_sort.py`: symbols, digits,
     * Latin case, Kana, Cyrillic, CJK pinyin, other) via the Python bridge and returns the
     * original indices in sorted order. Equal titles keep their original relative order (stable).
     *
     * Never throws for sorting problems: a bridge/Python/protocol failure falls back to the
     * original order (`titles.indices`). An empty list returns an empty list.
     */
    suspend fun sortTitleIndices(titles: List<String>): List<Int> =
        withContext(Dispatchers.IO) { TitleSorter(bridge).sort(titles) }

    /**
     * Lists every file inside the SAF tree [treeUri] as `/`-separated paths relative to the tree
     * root, sorted, files only (directories are descended into but not returned).
     *
     * @throws Exception with a readable Chinese message when the tree grant is missing or the
     *   provider cannot be read (e.g. `没有输出目录的访问权限，请重新选择输出目录`).
     */
    suspend fun listOutputFiles(treeUri: Uri): List<String> =
        withContext(Dispatchers.IO) { OutputFileLister.list(resolver, treeUri) }

    /**
     * Downloads lyrics for a public NetEase song or playlist as standalone `.lrc` files into the
     * user-granted `LRC` folder (SAF: [LyricsDownloadRequest.destinationTreeUri] is normally the
     * `Music` tree; the backend creates/uses `<tree>/LRC/`). No storage permission is needed and
     * API 26+ is supported.
     *
     * Events: a missing destination (or an unusable tree URI / lost grant) →
     * [LyricsDownloadEvent.Failed] without any network call (`请先选择歌词下载目录，建议选择 Music
     * 文件夹。` when [LyricsDownloadRequest.destinationTreeUri] is `null`); invalid input →
     * [LyricsDownloadEvent.Failed] with `请输入与所选类型对应的 ID 或网易云分享网址。`; otherwise
     * one [LyricsDownloadEvent.Progress] per processed song and a final
     * [LyricsDownloadEvent.Completed] (or [LyricsDownloadEvent.Failed] if the lookup fails before
     * any song is processed). Existing files (matched by `[id].lrc`) are skipped. Cancelling the
     * collecting coroutine stops between songs without leaving a partial file; see
     * [LyricsDownloadEvent].
     */
    fun downloadLyrics(request: LyricsDownloadRequest): Flow<LyricsDownloadEvent> = flow {
        // No destination folder: fail fast, before validation or any network lookup.
        val destinationError = lyricsDestinationError(request)
        if (destinationError != null) {
            emit(LyricsDownloadEvent.Failed(destinationError))
            return@flow
        }
        val sink = try {
            SafLyricsSink(resolver, request.destinationTreeUri!!)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            emit(LyricsDownloadEvent.Failed(describeThrowable(t)))
            return@flow
        }
        LyricsDownloader(bridge, sink).download(request).collect { emit(it) }
    }.flowOn(Dispatchers.IO)

    /**
     * Converts [request]'s tracks one at a time and emits [ConversionEvent]s. The returned flow is
     * cold: nothing happens until it is collected. Each collection acquires the backend-wide
     * [Mutex], so conversions started from multiple places run strictly one after another.
     *
     * For an interactive stop, keep collecting and return true from [stopRequested] until the
     * cancelled summary arrives. A write in progress finishes and reports its result without
     * starting source deletion. Cancelling the collector itself cannot deliver buffered events.
     *
     * Cancellation: collect this flow in a cancellable coroutine (e.g. `viewModelScope.launch`).
     * Cancellation takes effect between files; the file currently being converted is allowed to
     * finish its bridge conversion but is **not** committed to the output tree, the cache is
     * cleaned, and the flow ends with `CancellationException`. A cancellation that arrives during
     * the SAF commit lets that commit finish and stops before the next track. `ConversionSummary`
     * is only delivered when the run completes without cancellation.
     */
    fun convert(request: ConversionRequest, stopRequested: () -> Boolean = { false }): Flow<ConversionEvent> = flow {
        val tracks = request.tracks
        val byId = HashMap<String, SourceTrack>(tracks.size)
        for (track in tracks) byId[track.id] = track
        val engine = ConversionEngine(
            bridge = bridge,
            cacheRoot = cacheRoot,
            stager = AndroidTrackStager(resolver, byId),
            openTree = { shouldContinue ->
                SafTreeSink.open(
                    resolver, request.outputTreeUri,
                    backupDir = File(appContext.noBackupFilesDir, "overwrite"),
                    inputs = (tracks + request.retainedSources).flatMap { listOfNotNull(it.uri, it.lyricUri) },
                    shouldContinue = shouldContinue,
                )
            },
            availableBytes = { dir ->
                runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            },
            mutex = mutex,
            wavTranscoder = MediaCodecWavTranscoder(),
            deleteSource = AndroidSourceDeleter(resolver, byId),
        )
        val inputs = tracks.map { it.toInput() }
        val run = EngineRequest(
            tracks = inputs,
            options = request.options,
            reservedOutputs = request.reservedOutputs,
            retainedLyrics = request.retainedSources.mapNotNull { it.lyricUri?.let(::documentKey) }.toSet(),
            stopRequested = stopRequested,
        )
        engine.convert(run).collect { event ->
            emit(event.toPublic(tracks))
        }
    }.flowOn(Dispatchers.IO)

    private fun SourceTrack.toInput(): TrackInput = TrackInput(
        id = id,
        displayName = displayName,
        relativeDir = relativeDir,
        sizeBytes = sizeBytes,
        lyricKey = lyricUri?.let(::documentKey),
    )

    private fun EngineEvent.toPublic(tracks: List<SourceTrack>): ConversionEvent = when (this) {
        is EngineEvent.Started -> ConversionEvent.Started(total)
        is EngineEvent.TrackStarted -> ConversionEvent.TrackStarted(index, total, tracks[index])
        is EngineEvent.TrackFinished -> {
            val track = tracks[index]
            val result = TrackResult(
                track = track,
                status = outcome.status,
                reason = outcome.reason,
                title = outcome.title,
                artist = outcome.artist,
                album = outcome.album,
                format = outcome.format,
                special = outcome.special,
                outputUri = outcome.outputUri?.let { Uri.parse(it) },
                outputRelativePath = outcome.outputRelativePath,
                outputDisplayName = outcome.outputDisplayName,
            )
            ConversionEvent.TrackFinished(index, result)
        }
        is EngineEvent.Completed -> ConversionEvent.Completed(summary)
    }

    companion object {
        private const val CACHE_DIR_NAME = "ncm-backend"

        @Volatile
        private var instance: NcmBackend? = null

        /**
         * Returns the process-wide backend instance. The application context is retained, so
         * callers may pass an Activity context safely.
         */
        @JvmStatic
        fun getInstance(context: Context): NcmBackend {
            instance?.let { return it }
            val appContext = context.applicationContext ?: context
            return synchronized(this) {
                instance ?: NcmBackend(appContext, defaultBridge(appContext)).also { instance = it }
            }
        }
    }
}
