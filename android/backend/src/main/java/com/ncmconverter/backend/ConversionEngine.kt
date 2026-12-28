package com.ncmconverter.backend

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** URI-free request passed to [ConversionEngine]. */
internal data class EngineRequest(
    val tracks: List<TrackInput>,
    val options: ConversionOptions,
    val reservedOutputs: Set<String> = emptySet(),
    val retainedLyrics: Set<String> = emptySet(),
    val stopRequested: () -> Boolean = { false },
)

/** Internal counterpart of [ConversionEvent]. */
internal sealed class EngineEvent {
    data class Started(val total: Int) : EngineEvent()
    data class TrackStarted(val index: Int, val total: Int, val track: TrackInput) : EngineEvent()
    data class TrackFinished(val index: Int, val outcome: TrackOutcome) : EngineEvent()
    data class Completed(val summary: ConversionSummary) : EngineEvent()
}

/** URI-free counterpart of [TrackResult]. `outputUri` is the document URI string. */
internal data class TrackOutcome(
    val status: TrackStatus,
    val reason: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val format: String = "",
    val special: Boolean = false,
    val outputUri: String? = null,
    val outputRelativePath: String? = null,
    val outputDisplayName: String? = null,
)

internal data class StageResult(
    /** Non-null when the paired `.lrc` could not be staged; conversion may still proceed. */
    val lyricError: String? = null,
)

/** Copies one track's source file (and optional paired `.lrc`) into the local cache. */
internal interface TrackStager {
    /**
     * @throws Exception when the audio couldn't be read/staged. Lyric failures must instead be
     *   reported through [StageResult.lyricError] so the audio conversion can still run.
     */
    fun stage(track: TrackInput, audioTarget: File, lyricTarget: File?): StageResult
}

internal class SummaryAccumulator(private val total: Int) {
    var succeeded: Int = 0
        private set
    var partial: Int = 0
        private set
    var skipped: Int = 0
        private set
    var failed: Int = 0
        private set

    fun record(status: TrackStatus) {
        when (status) {
            TrackStatus.OK -> succeeded++
            TrackStatus.PARTIAL -> partial++
            TrackStatus.SKIPPED -> skipped++
            TrackStatus.FAILED -> failed++
        }
    }

    fun build(cancelled: Boolean): ConversionSummary =
        ConversionSummary(total, succeeded, partial, skipped, failed, cancelled)
}

/**
 * Conversion orchestration, independent of Android classes so it can be exercised by plain JVM
 * tests with a fake bridge, stager and output tree.
 *
 * Ordering and failure semantics:
 *  - Calls are serialized by [mutex] (one conversion at a time per backend instance).
 *  - For each track a unique scratch directory `convert-<uuid>/track-<i>/{input,output}` is used
 *    and deleted right after the track finishes; the whole job directory is deleted in `finally`.
 *  - Staging + bridge conversion run under `NonCancellable`, so a cancelled coroutine finishes the
 *    current file's conversion; it is then **not committed**, the cache is cleaned and the flow
 *    ends with cancellation. A cancellation that arrives during the commit lets the commit finish
 *    and stops before the next track.
 *  - Business failures never propagate: they become [TrackStatus.FAILED] outcomes.
 */
internal class ConversionEngine(
    private val bridge: NcmBridge,
    private val cacheRoot: File,
    private val stager: TrackStager,
    private val openTree: (shouldContinue: () -> Boolean) -> TreeSink,
    private val availableBytes: (File) -> Long,
    private val mutex: Mutex,
    private val wavTranscoder: WavTranscoder? = null,
    private val deleteSource: SourceDeleter = SourceDeleter { null },
) {
    fun convert(request: EngineRequest): Flow<EngineEvent> = flow {
        mutex.withLock {
            runConversion(request)
        }
    }

    private data class PreparedConverted(
        val response: BridgeConvertResponse,
        val outputFile: File,
        val outputRelPath: String,
        val sidecarFile: File?,
        val sidecarRelPath: String?,
        val notes: String?,
    )

    private sealed class Prepared {
        data class Terminal(val outcome: TrackOutcome) : Prepared()
        data class Converted(val value: PreparedConverted) : Prepared()
    }

    private suspend fun FlowCollector<EngineEvent>.runConversion(request: EngineRequest) {
        val total = request.tracks.size
        val summary = SummaryAccumulator(total)
        emit(EngineEvent.Started(total))
        if (total == 0) {
            emit(EngineEvent.Completed(summary.build(cancelled = false)))
            return
        }

        val jobRoot = File(cacheRoot, "convert-${UUID.randomUUID()}")
        try {
            val cacheFailure = try {
                ensureCacheRoot()
                null
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                "无法准备缓存目录：${messageOf(t)}"
            }
            if (cacheFailure != null) {
                failAll(request.tracks, summary, cacheFailure)
                emit(EngineEvent.Completed(summary.build(cancelled = false)))
                return
            }

            val job = currentCoroutineContext()[Job]
            val tree: TreeSink = try {
                openTree { job?.isActive != false && !request.stopRequested() }
            } catch (t: Throwable) {
                if (t is CancellationException && job?.isActive != false && request.stopRequested()) {
                    emit(EngineEvent.Completed(summary.build(cancelled = true)))
                    return
                }
                if (t is CancellationException) throw t
                val reason = "无法访问输出目录：${messageOf(t)}"
                failAll(request.tracks, summary, reason)
                emit(EngineEvent.Completed(summary.build(cancelled = false)))
                return
            }

            val committer = OutputCommitter(tree, request.options.conflictPolicy, request.reservedOutputs)
            // A failed, skipped or not-yet-processed source keeps its claim on the shared LRC.
            val lyricUsers = request.tracks.mapNotNull { it.lyricKey }.groupingBy { it }.eachCount().toMutableMap()
            for ((index, track) in request.tracks.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (request.stopRequested()) break
                emit(EngineEvent.TrackStarted(index, total, track))

                val prepared = withContext(NonCancellable) {
                    prepareTrack(jobRoot, index, track, request.options, tree)
                }
                currentCoroutineContext().ensureActive()
                if (request.stopRequested()) break
                val outcome = try {
                    withContext(NonCancellable) {
                        val committed = commitPrepared(prepared, committer)
                        // Consult the original job, not this NonCancellable write context.
                        if (job?.isActive == false || request.stopRequested()) {
                            committed
                        } else {
                            applySourceDeletion(committed, track, request, lyricUsers)
                        }
                    }
                } finally {
                    runCatching { File(jobRoot, "track-$index").deleteRecursively() }
                }
                summary.record(outcome.status)
                emit(EngineEvent.TrackFinished(index, outcome))
            }

            emit(EngineEvent.Completed(summary.build(cancelled = request.stopRequested())))
        } finally {
            runCatching { jobRoot.deleteRecursively() }
        }
    }

    private suspend fun FlowCollector<EngineEvent>.failAll(
        tracks: List<TrackInput>,
        summary: SummaryAccumulator,
        reason: String,
    ) {
        for ((index, track) in tracks.withIndex()) {
            emit(EngineEvent.TrackStarted(index, tracks.size, track))
            val outcome = TrackOutcome(status = TrackStatus.FAILED, reason = reason)
            summary.record(outcome.status)
            emit(EngineEvent.TrackFinished(index, outcome))
        }
    }

    private fun ensureCacheRoot() {
        if (cacheRoot.exists() && !cacheRoot.isDirectory) {
            throw IOException("缓存路径不是目录：${cacheRoot.absolutePath}")
        }
        if (!cacheRoot.exists() && !cacheRoot.mkdirs()) {
            throw IOException("无法创建缓存目录：${cacheRoot.absolutePath}")
        }
        // Serialized by the mutex, so any leftover convert-* directory is from a crashed run.
        cacheRoot.listFiles()?.forEach { child ->
            if (child.name.startsWith(JOB_PREFIX)) runCatching { child.deleteRecursively() }
        }
    }

    private fun prepareTrack(
        jobRoot: File,
        index: Int,
        track: TrackInput,
        options: ConversionOptions,
        tree: TreeSink,
    ): Prepared {
        val trackDir = File(jobRoot, "track-$index")
        return try {
            val margin = MIN_FREE_MARGIN_BYTES
            if (track.sizeBytes > 0) {
                val free = availableBytes(cacheRoot)
                if (free < track.sizeBytes + margin) {
                    return Prepared.Terminal(
                        failedOutcome(
                            "缓存空间不足：无法暂存源文件（需要约 ${formatMiB(track.sizeBytes + margin)}，可用 ${formatMiB(free)}）"
                        )
                    )
                }
            }
            val inputDir = File(trackDir, "input")
            val outputDir = File(trackDir, "output")
            if (!inputDir.mkdirs() || !outputDir.mkdirs()) {
                return Prepared.Terminal(failedOutcome("无法创建缓存工作目录：${trackDir.absolutePath}"))
            }

            val stageName = FileNames.sanitizeFileName(track.displayName, fallbackStem = "track-${index + 1}")
            val audioTarget = File(inputDir, stageName)
            val lyricTarget = if (options.embedLyrics) {
                File(inputDir, FileNames.lyricsStageName(stageName))
            } else {
                null
            }
            val stageResult = try {
                stager.stage(track, audioTarget, lyricTarget)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return Prepared.Terminal(failedOutcome("源文件暂存失败：${messageOf(t)}"))
            }
            if (!audioTarget.isFile) {
                return Prepared.Terminal(failedOutcome("源文件暂存失败：暂存文件不存在"))
            }
            val lyricsNote = stageResult.lyricError?.takeIf { it.isNotBlank() }

            val stagedSize = audioTarget.length()
            val freeAfterStage = availableBytes(cacheRoot)
            if (freeAfterStage < stagedSize + margin) {
                return Prepared.Terminal(
                    failedOutcome(
                        "缓存空间不足：无法写出转换结果（需要约 ${formatMiB(stagedSize + margin)}，可用 ${formatMiB(freeAfterStage)}）"
                    )
                )
            }

            val requestJson = BridgeProtocol.buildRequestJson(
                sourcePath = audioTarget.absolutePath,
                outDir = outputDir.absolutePath,
                template = options.template,
                conflict = options.conflictPolicy.bridgeValue,
                baseRelDir = FileNames.baseRelDir(track.relativeDir, options.keepDirectoryStructure),
                existingNames = tree.existingNames.toList(),
                embedLyrics = options.embedLyrics,
                lyricsMode = options.lyricsMode.bridgeValue,
                toWav = options.toWav,
            )
            val rawResponse = try {
                bridge.convert(requestJson)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return Prepared.Terminal(failedOutcome("Python 转换调用失败：${messageOf(t)}"))
            }
            val response = BridgeProtocol.parseConvert(rawResponse)
                ?: return Prepared.Terminal(
                    failedOutcome("bridge 响应无法解析：${rawResponse.take(200)}")
                )

            val metadata = TrackOutcome(
                status = response.status,
                reason = response.reason,
                title = response.title,
                artist = response.artist,
                album = response.album,
                format = response.format,
                special = response.special,
            )
            if (response.status == TrackStatus.FAILED || response.status == TrackStatus.SKIPPED) {
                return Prepared.Terminal(
                    metadata.copy(
                        reason = joinReasons(response.reason, lyricsNote),
                        outputUri = null,
                        outputRelativePath = null,
                        outputDisplayName = null,
                    )
                )
            }

            val outputRelRaw = response.outputRelPath
            val outputRel = outputRelRaw?.let { FileNames.normalizeRelativePath(it) }
            if (outputRel == null) {
                return Prepared.Terminal(
                    withMetadata(
                        failedOutcome("bridge 返回了非法或缺失的输出路径：${outputRelRaw ?: "(null)"}"),
                        metadata,
                    )
                )
            }
            val outputFile: File
            if (options.toWav) {
                // WAV mode: the bridge resolved the `.wav` / `.lrc` target names and wrote the
                // sidecar locally; `wavSourcePath` is the local FLAC/MP3 to decode on-device.
                val sourceRaw = response.wavSourcePath
                if (sourceRaw.isNullOrEmpty()) {
                    return Prepared.Terminal(
                        withMetadata(failedOutcome("bridge 未返回 WAV 解码源文件路径"), metadata)
                    )
                }
                val wavSource = File(sourceRaw)
                val inside = isInsideDirectory(wavSource, outputDir) || isInsideDirectory(wavSource, inputDir)
                if (!inside || !wavSource.isFile) {
                    return Prepared.Terminal(
                        withMetadata(
                            failedOutcome("WAV 解码源文件缺失或位于工作目录之外：$sourceRaw"),
                            metadata,
                        )
                    )
                }
                if (FileNames.extensionOf(outputRel) != "wav") {
                    return Prepared.Terminal(
                        withMetadata(
                            failedOutcome("WAV 模式的输出路径必须以 .wav 结尾：$outputRel"),
                            metadata,
                        )
                    )
                }
                val transcoder = wavTranscoder
                    ?: return Prepared.Terminal(
                        withMetadata(failedOutcome("WAV 转码器未配置"), metadata)
                    )
                val wavTarget = File(outputDir, ".wav-${UUID.randomUUID()}.wav")
                try {
                    transcoder.transcode(wavSource, wavTarget)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    runCatching { wavTarget.delete() }
                    val reason = if (t is WavTranscodeException) {
                        messageOf(t)
                    } else {
                        "WAV 转换失败：${messageOf(t)}"
                    }
                    return Prepared.Terminal(withMetadata(failedOutcome(reason), metadata))
                }
                if (!wavTarget.isFile || wavTarget.length() <= 0L) {
                    runCatching { wavTarget.delete() }
                    return Prepared.Terminal(
                        withMetadata(failedOutcome("WAV 转换失败：未生成有效的 WAV 文件"), metadata)
                    )
                }
                outputFile = wavTarget
            } else {
                val outputPathRaw = response.outputPath
                if (outputPathRaw.isNullOrEmpty()) {
                    return Prepared.Terminal(
                        withMetadata(failedOutcome("bridge 未返回本地输出文件路径"), metadata)
                    )
                }
                val candidate = File(outputPathRaw)
                if (!isInsideDirectory(candidate, outputDir) || !candidate.isFile) {
                    return Prepared.Terminal(
                        withMetadata(
                            failedOutcome("bridge 输出文件缺失或位于输出目录之外：$outputPathRaw"),
                            metadata,
                        )
                    )
                }
                outputFile = candidate
            }

            var sidecarFile: File? = null
            var sidecarRel: String? = null
            var sidecarNote: String? = null
            if (response.sidecarPath != null || response.sidecarRelPath != null) {
                val sFile = response.sidecarPath?.let { File(it) }
                val sRel = response.sidecarRelPath?.let { FileNames.normalizeRelativePath(it) }
                when {
                    sFile == null || !isInsideDirectory(sFile, outputDir) || !sFile.isFile ->
                        sidecarNote = "歌词文件未在暂存目录中找到：${response.sidecarPath ?: "(null)"}"
                    sRel == null ->
                        sidecarNote = "bridge 返回了非法歌词路径：${response.sidecarRelPath ?: "(null)"}"
                    !FileNames.isSidecarFor(outputRel, sRel) ->
                        sidecarNote = "歌词路径与音频输出不一致：$sRel"
                    else -> {
                        sidecarFile = sFile
                        sidecarRel = sRel
                    }
                }
            }

            Prepared.Converted(
                PreparedConverted(
                    response = response,
                    outputFile = outputFile,
                    outputRelPath = outputRel,
                    sidecarFile = sidecarFile,
                    sidecarRelPath = sidecarRel,
                    notes = joinReasons(lyricsNote, sidecarNote).ifEmpty { null },
                )
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Prepared.Terminal(failedOutcome("转换准备失败：${messageOf(t)}"))
        }
    }

    private fun commitPrepared(
        prepared: Prepared,
        committer: OutputCommitter,
    ): TrackOutcome {
        return when (prepared) {
            is Prepared.Terminal -> prepared.outcome
            is Prepared.Converted -> {
                val value = prepared.value
                val response = value.response
                val base = TrackOutcome(
                    status = response.status,
                    reason = response.reason,
                    title = response.title,
                    artist = response.artist,
                    album = response.album,
                    format = response.format,
                    special = response.special,
                )
                try {
                    val outcome = committer.commit(
                        CommitPlan(
                            outputRelPath = value.outputRelPath,
                            localFile = value.outputFile,
                            mimeType = FileNames.mimeTypeFor(value.outputRelPath, response.format),
                            sidecarRelPath = value.sidecarRelPath,
                            sidecarFile = value.sidecarFile,
                        )
                    )
                    when (outcome) {
                        is CommitOutcome.Skipped -> base.copy(
                            status = TrackStatus.SKIPPED,
                            reason = joinReasons(response.reason, value.notes, outcome.reason),
                            outputUri = null,
                            outputRelativePath = null,
                            outputDisplayName = null,
                        )
                        is CommitOutcome.Failed -> base.copy(
                            status = TrackStatus.FAILED,
                            reason = joinReasons(response.reason, value.notes, outcome.reason),
                            outputUri = null,
                            outputRelativePath = null,
                            outputDisplayName = null,
                        )
                        is CommitOutcome.Committed -> {
                            val degraded = value.notes != null || outcome.sidecarFailureReason != null
                            base.copy(
                                status = if (response.status == TrackStatus.OK && degraded) {
                                    TrackStatus.PARTIAL
                                } else {
                                    response.status
                                },
                                reason = joinReasons(
                                    response.reason,
                                    value.notes,
                                    outcome.sidecarFailureReason,
                                ),
                                outputUri = outcome.outputUri,
                                outputRelativePath = outcome.outputRelativePath,
                                outputDisplayName = outcome.outputDisplayName,
                            )
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    base.copy(
                        status = TrackStatus.FAILED,
                        reason = joinReasons(
                            response.reason,
                            value.notes,
                            "写入输出目录失败：${messageOf(t)}",
                        ),
                        outputUri = null,
                        outputRelativePath = null,
                        outputDisplayName = null,
                    )
                }
            }
        }
    }

    private fun failedOutcome(reason: String, metadata: TrackOutcome? = null): TrackOutcome =
        TrackOutcome(
            status = TrackStatus.FAILED,
            reason = reason,
            title = metadata?.title ?: "",
            artist = metadata?.artist ?: "",
            album = metadata?.album ?: "",
            format = metadata?.format ?: "",
            special = metadata?.special ?: false,
        )

    /**
     * Applies [ConversionOptions.deleteSource] after the commit decision: only a final
     * [TrackStatus.OK] deletes the source audio and its paired lyric; PARTIAL / SKIPPED / FAILED
     * keep them. A deletion failure downgrades the result to PARTIAL with a readable reason.
     *
     * On success the OK reason gets an informational note (matching the prototype notes):
     * `已删除原文件及同名 LRC` when a paired lyric was deleted, `已删除原文件` otherwise.
     */
    private fun applySourceDeletion(
        outcome: TrackOutcome,
        track: TrackInput,
        request: EngineRequest,
        lyricUsers: MutableMap<String, Int>,
    ): TrackOutcome {
        if (!request.options.deleteSource || outcome.status != TrackStatus.OK) return outcome
        val key = track.lyricKey
        val deleteLyric = key != null && key !in request.retainedLyrics && lyricUsers[key] == 1
        val failure = try {
            deleteSource.delete(if (deleteLyric) track else track.copy(lyricKey = null))
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            messageOf(t)
        }
        if (failure == null) {
            if (key != null) lyricUsers[key] = lyricUsers.getValue(key) - 1
            val note = if (deleteLyric) DELETED_WITH_LYRIC_NOTE else DELETED_AUDIO_NOTE
            return outcome.copy(reason = joinReasons(outcome.reason, note))
        }
        return outcome.copy(
            status = TrackStatus.PARTIAL,
            reason = joinReasons(outcome.reason, "原文件删除失败：$failure"),
        )
    }

    /** Replaces the failure reason while keeping the bridge-reported tags. */
    private fun withMetadata(failure: TrackOutcome, metadata: TrackOutcome): TrackOutcome =
        failure.copy(
            title = metadata.title,
            artist = metadata.artist,
            album = metadata.album,
            format = metadata.format,
            special = metadata.special,
        )

    private fun isInsideDirectory(file: File, dir: File): Boolean {
        return try {
            val dirPath = dir.canonicalFile.toPath()
            val filePath = file.canonicalFile.toPath()
            filePath.startsWith(dirPath) && filePath != dirPath
        } catch (_: IOException) {
            false
        }
    }

    private fun messageOf(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private fun formatMiB(bytes: Long): String =
        String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))

    internal companion object {
        const val JOB_PREFIX = "convert-"
        const val MIN_FREE_MARGIN_BYTES = 16L * 1024 * 1024
        const val DELETED_WITH_LYRIC_NOTE = "已删除原文件及同名 LRC"
        const val DELETED_AUDIO_NOTE = "已删除原文件"
    }
}
