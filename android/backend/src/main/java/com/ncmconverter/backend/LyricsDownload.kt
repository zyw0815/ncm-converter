package com.ncmconverter.backend

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Which NetEase entity [LyricsDownloadRequest.input] points at. */
enum class LyricsTargetKind { SONG, PLAYLIST }

/**
 * Input for a standalone lyrics download: a public song or playlist, given as a numeric ID, a
 * `music.163.com` link or a `163cn.tv` share link.
 *
 * [destinationTreeUri] is a SAF tree URI (from `ACTION_OPEN_DOCUMENT_TREE`, persisted by the app)
 * for the folder that contains (or is) the `LRC` folder. Convention: the caller selects the parent
 * folder — normally `Music` — and the backend writes into `<tree>/LRC/`, creating the `LRC`
 * sub-folder when needed. If the selected folder itself is named `LRC`, files are written directly
 * into it. When `null`, [NcmBackend.downloadLyrics] fails fast with
 * `请先选择歌词下载目录，建议选择 Music 文件夹。` without touching the network.
 *
 * SAF is used instead of MediaStore because Android 11+ refuses to create non-media files
 * (`text/plain` `.lrc`) under `Music` through `MediaStore.Files`; the user therefore grants the
 * folder once. No storage permission is required and API 26+ is supported.
 */
data class LyricsDownloadRequest(
    val kind: LyricsTargetKind,
    val input: String,
    val destinationTreeUri: Uri? = null,
)

/**
 * Totals of one standalone lyrics download.
 *
 * [total] is the number of songs resolved from the input; `saved + skipped + missing + failed`
 * equals the number of songs processed (less than [total] when [cancelled] is `true`, because
 * cancellation stops between songs). [errors] holds `"<song id>: <reason>"` entries for failures.
 */
data class LyricsDownloadSummary(
    val total: Int,
    val saved: Int,
    val skipped: Int,
    val missing: Int,
    val failed: Int,
    val cancelled: Boolean = false,
    val errors: List<String> = emptyList(),
)

/**
 * Events emitted by [NcmBackend.downloadLyrics], in this order: one [Progress] per processed song
 * (after its file is on disk, or after it was skipped / found missing / failed), then either
 * [Completed] or [Failed].
 *
 * Cancellation: cancel the coroutine that collects the flow. Cancellation takes effect between
 * songs — the song currently being fetched is finished and written atomically (never a partial
 * file), then the flow stops without emitting further events. Because a cancelled collector cannot
 * receive events, callers should derive the cancelled summary from the last [Progress] counters.
 * [LyricsDownloadSummary.cancelled] is `true` when the downloader itself observed cancellation.
 *
 * [Progress.status] is a human-readable note such as `186016：已保存`, `186016：已存在，跳过`,
 * `186016：无歌词` or `186016：失败`.
 */
sealed class LyricsDownloadEvent {
    data class Progress(
        val done: Int,
        val total: Int,
        val status: String,
        val saved: Int,
        val skipped: Int,
        val missing: Int,
        val failed: Int,
    ) : LyricsDownloadEvent()

    data class Completed(val summary: LyricsDownloadSummary) : LyricsDownloadEvent()

    data class Failed(val reason: String) : LyricsDownloadEvent()
}

/** One song resolved by `lyrics_plan` (bridge): its filename and whether it already exists. */
internal data class LyricsPlanItem(
    val songId: Long,
    val fileName: String,
    val skip: Boolean,
)

/** Outcome of writing one `.lrc` file to the destination. */
internal sealed class LyricsWriteResult {
    data class Saved(val uri: String? = null) : LyricsWriteResult()
    data class Skipped(val reason: String) : LyricsWriteResult()
    data class Failed(val reason: String) : LyricsWriteResult()
}

/**
 * Destination for standalone lyrics downloads. Production uses a user-granted SAF folder
 * ([SafLyricsSink]); JVM tests use an in-memory fake.
 */
internal interface LyricsSink {
    /**
     * Display names of every file currently in `<selected folder>/LRC` (used by the bridge's skip
     * rules). Throws a readable exception when the destination is unavailable (lost grant, ...).
     */
    fun existingNames(): List<String>

    /**
     * Writes one complete `.lrc` file atomically (never leaves a partial file). Returns
     * [LyricsWriteResult.Skipped] if a file with that exact name already exists.
     */
    fun write(fileName: String, content: String): LyricsWriteResult
}

/**
 * Orchestrates a standalone lyrics download independent of Android classes so it can be exercised
 * by plain JVM tests with a fake bridge and a fake [LyricsSink].
 *
 * The Python bridge does input validation, playlist expansion, naming and skip decisions; this
 * class sequences the per-song fetch/write and builds progress counters. Cancellation is handled
 * between songs: the current song's fetch + atomic write run under [NonCancellable], then the loop
 * stops before the next song.
 */
internal class LyricsDownloader(
    private val bridge: NcmBridge,
    private val sink: LyricsSink,
) {
    internal sealed class RunOutcome {
        data class Completed(val summary: LyricsDownloadSummary) : RunOutcome()
        data class Failed(val reason: String) : RunOutcome()
    }

    fun download(request: LyricsDownloadRequest): Flow<LyricsDownloadEvent> = flow {
        when (val outcome = run(request) { progress -> emit(progress) }) {
            is RunOutcome.Failed -> emit(LyricsDownloadEvent.Failed(outcome.reason))
            is RunOutcome.Completed -> {
                // A cancelled run (collector cancelled / operator like `first` or `take` stopped
                // the flow) must not emit again: the collector is gone and Flow exception
                // transparency forbids emitting after a cancelled emission.
                if (!outcome.summary.cancelled) emit(LyricsDownloadEvent.Completed(outcome.summary))
            }
        }
    }

    /**
     * Runs the whole download, calling [emitProgress] after every processed song.
     *
     * A [CancellationException] thrown by [emitProgress] (the collector was cancelled) is caught
     * and recorded as `cancelled = true`; the returned summary is still useful to direct callers.
     */
    internal suspend fun run(
        request: LyricsDownloadRequest,
        emitProgress: suspend (LyricsDownloadEvent.Progress) -> Unit,
    ): RunOutcome {
        val kind = when (request.kind) {
            LyricsTargetKind.SONG -> "song"
            LyricsTargetKind.PLAYLIST -> "playlist"
        }
        if (!currentCoroutineContext().isActive) {
            return RunOutcome.Completed(LyricsDownloadSummary(0, 0, 0, 0, 0, cancelled = true))
        }

        // 1. Existing file names in the destination LRC folder. When the destination is
        //    unavailable we still validate the input first so invalid input keeps its exact message.
        val existingNames: List<String> = try {
            sink.existingNames()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            // The exact invalid-input message wins over a destination/platform error, without
            // doing a network lookup on an unsupported system.
            val probeRaw = try {
                bridge.lyricsPlan(
                    BridgeProtocol.buildLyricsPlanJson(kind, request.input, emptyList(), validateOnly = true)
                )
            } catch (t2: Throwable) {
                if (t2 is CancellationException) throw t2
                null
            }
            return when (probeRaw?.let { BridgeProtocol.parseLyricsPlan(it) }) {
                is BridgeLyricsPlanResult.InvalidInput ->
                    RunOutcome.Failed(INVALID_LYRICS_INPUT_MESSAGE)
                else -> RunOutcome.Failed(describeThrowable(t))
            }
        }

        // 2. Resolve input, playlist and file names (also validates the input).
        val plan = plan(kind, request.input, existingNames)
        if (!currentCoroutineContext().isActive) {
            val total = (plan as? BridgeLyricsPlanResult.Ok)?.items?.size ?: 0
            return RunOutcome.Completed(
                LyricsDownloadSummary(total, 0, 0, 0, 0, cancelled = true)
            )
        }
        val items = when (plan) {
            is BridgeLyricsPlanResult.InvalidInput ->
                return RunOutcome.Failed(INVALID_LYRICS_INPUT_MESSAGE)
            is BridgeLyricsPlanResult.Failed -> return RunOutcome.Failed(plan.reason)
            is BridgeLyricsPlanResult.Ok -> plan.items
        }

        // 3. Process songs one at a time.
        val total = items.size
        var saved = 0
        var skipped = 0
        var missing = 0
        var failed = 0
        val errors = ArrayList<String>()
        var cancelled = false
        for ((index, item) in items.withIndex()) {
            if (!currentCoroutineContext().isActive) {
                cancelled = true
                break
            }
            val outcome: String = if (item.skip) {
                skipped++
                OUTCOME_SKIPPED
            } else {
                // The current song is finished and written atomically even if cancellation
                // arrives while it is being fetched; the loop then stops before the next song.
                val song = withContext(NonCancellable) { fetchAndSave(item) }
                when (song) {
                    is SongOutcome.Saved -> {
                        saved++
                        OUTCOME_SAVED
                    }
                    is SongOutcome.Skipped -> {
                        skipped++
                        OUTCOME_SKIPPED
                    }
                    is SongOutcome.Missing -> {
                        missing++
                        OUTCOME_MISSING
                    }
                    is SongOutcome.Failed -> {
                        failed++
                        errors.add("${item.songId}: ${song.reason}")
                        OUTCOME_FAILED
                    }
                }
            }
            val progress = LyricsDownloadEvent.Progress(
                done = index + 1,
                total = total,
                status = "${item.songId}：$outcome",
                saved = saved,
                skipped = skipped,
                missing = missing,
                failed = failed,
            )
            try {
                emitProgress(progress)
            } catch (_: CancellationException) {
                cancelled = true
                break
            }
        }
        return RunOutcome.Completed(
            LyricsDownloadSummary(
                total = total,
                saved = saved,
                skipped = skipped,
                missing = missing,
                failed = failed,
                cancelled = cancelled,
                errors = errors.toList(),
            )
        )
    }

    private fun plan(
        kind: String,
        input: String,
        existingNames: List<String>,
    ): BridgeLyricsPlanResult {
        val raw = try {
            bridge.lyricsPlan(BridgeProtocol.buildLyricsPlanJson(kind, input, existingNames))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return BridgeLyricsPlanResult.Failed("歌词查询失败：${describeThrowable(t)}")
        }
        return BridgeProtocol.parseLyricsPlan(raw)
    }

    private sealed class SongOutcome {
        object Saved : SongOutcome()
        object Skipped : SongOutcome()
        object Missing : SongOutcome()
        data class Failed(val reason: String) : SongOutcome()
    }

    private fun fetchAndSave(item: LyricsPlanItem): SongOutcome {
        val fetched: BridgeLyricsFetchResult = try {
            BridgeProtocol.parseLyricsFetch(bridge.lyricsFetch(item.songId))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return SongOutcome.Failed("歌词获取失败：${describeThrowable(t)}")
        }
        val lyrics = when (fetched) {
            is BridgeLyricsFetchResult.Missing -> return SongOutcome.Missing
            is BridgeLyricsFetchResult.Failed -> return SongOutcome.Failed(fetched.reason)
            is BridgeLyricsFetchResult.Ok -> fetched.lyrics
        }
        return try {
            when (val written = sink.write(item.fileName, lyrics)) {
                is LyricsWriteResult.Saved -> SongOutcome.Saved
                is LyricsWriteResult.Skipped -> SongOutcome.Skipped
                is LyricsWriteResult.Failed -> SongOutcome.Failed(written.reason)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            SongOutcome.Failed("写入歌词文件失败：${describeThrowable(t)}")
        }
    }

    private fun describeThrowable(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    internal companion object {
        const val MISSING_DESTINATION_MESSAGE = "请先选择歌词下载目录，建议选择 Music 文件夹。"
        const val INVALID_LYRICS_INPUT_MESSAGE = "请输入与所选类型对应的 ID 或网易云分享网址。"
        const val OUTCOME_SAVED = "已保存"
        const val OUTCOME_SKIPPED = "已存在，跳过"
        const val OUTCOME_MISSING = "无歌词"
        const val OUTCOME_FAILED = "失败"
    }
}

/**
 * Returns the readable failure for a request without a destination folder, or `null` when a
 * destination tree URI is present. The check happens before any bridge/network call.
 */
internal fun lyricsDestinationError(request: LyricsDownloadRequest): String? =
    if (request.destinationTreeUri == null) LyricsDownloader.MISSING_DESTINATION_MESSAGE else null
