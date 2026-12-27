package com.ncmconverter.backend

import android.content.Context
import android.net.Uri
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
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
 *
 * All conversion business errors are reported through [TrackResult.status] / [TrackResult.reason];
 * `convert` never throws them. [preview] never throws for bad input: it falls back to filename
 * based metadata with `format = "?"` (NCM) or the file extension (MP3/FLAC) and logs the failure.
 */
class NcmBackend private constructor(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val resolver = appContext.contentResolver
    private val mutex = Mutex()
    private val bridge: NcmBridge = ChaquopyBridge(appContext)
    private val cacheRoot = File(appContext.cacheDir, CACHE_DIR_NAME)
    private val importer = TrackImporter(resolver)
    private val previewLoader = TrackPreviewLoader(appContext, bridge, cacheRoot)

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

    /**
     * Converts [request]'s tracks one at a time and emits [ConversionEvent]s. The returned flow is
     * cold: nothing happens until it is collected. Each collection acquires the backend-wide
     * [Mutex], so conversions started from multiple places run strictly one after another.
     *
     * Cancellation: collect this flow in a cancellable coroutine (e.g. `viewModelScope.launch`).
     * Cancellation takes effect between files; the file currently being converted is allowed to
     * finish its bridge conversion but is **not** committed to the output tree, the cache is
     * cleaned, and the flow ends with `CancellationException`. A cancellation that arrives during
     * the SAF commit lets that commit finish and stops before the next track. `ConversionSummary`
     * is only delivered when the run completes without cancellation.
     */
    fun convert(request: ConversionRequest): Flow<ConversionEvent> = flow {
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
                    inputs = tracks.flatMap { listOfNotNull(it.uri, it.lyricUri) },
                    shouldContinue = shouldContinue,
                )
            },
            availableBytes = { dir ->
                runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            },
            mutex = mutex,
        )
        val inputs = tracks.map { it.toInput() }
        engine.convert(EngineRequest(inputs, request.options)).collect { event ->
            emit(event.toPublic(tracks))
        }
    }.flowOn(Dispatchers.IO)

    private fun SourceTrack.toInput(): TrackInput = TrackInput(
        id = id,
        displayName = displayName,
        relativeDir = relativeDir,
        sizeBytes = sizeBytes,
        hasLyric = lyricUri != null,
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
                instance ?: NcmBackend(appContext).also { instance = it }
            }
        }
    }
}
