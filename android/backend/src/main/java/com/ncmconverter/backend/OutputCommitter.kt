package com.ncmconverter.backend

import java.io.File

/**
 * URI-free description of a track, used by [ConversionEngine]. The Android layer maps
 * [SourceTrack] to this and keeps the URIs on its side.
 */
internal data class TrackInput(
    val id: String,
    val displayName: String,
    val relativeDir: String,
    val sizeBytes: Long,
    val lyricKey: String?,
) {
    val hasLyric: Boolean get() = lyricKey != null
}

/** Result of one write into the output tree. */
internal sealed class SinkResult {
    /** Written. [actualRelativePath] is the real path after any provider-side name adjustment. */
    data class Success(val actualRelativePath: String, val documentUri: String? = null) : SinkResult()

    /** Only returned by [TreeSink.overwriteFile] when the target no longer exists. */
    data class Missing(val reason: String) : SinkResult()

    data class Failure(val reason: String) : SinkResult()
}

/**
 * Abstraction over the user-chosen output tree (SAF in production, an in-memory fake in JVM
 * tests). Implementations must keep [existingNames] up to date after every successful write or
 * delete; names are `/`-separated paths relative to the tree root and include the audio files,
 * sidecar `.lrc` files and any other pre-existing files.
 */
internal interface TreeSink {
    val existingNames: MutableSet<String>

    /** Creates a new file (never overwrites). Providers may adjust the name on conflict. */
    fun createFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult

    /**
     * Overwrites an existing file with `openOutputStream(..., "wt")`-like semantics.
     * Must never fall back to creating a renamed file. Returns [SinkResult.Missing] when the
     * target does not exist (e.g. it was deleted after the initial enumeration).
     */
    fun overwriteFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult

    /** Best-effort delete of a file that this run created; used to undo a provider-side rename. */
    fun deleteFile(relativePath: String): Boolean
}

internal data class CommitPlan(
    val outputRelPath: String,
    val localFile: File,
    val mimeType: String,
    val sidecarRelPath: String? = null,
    val sidecarFile: File? = null,
)

internal sealed class CommitOutcome {
    data class Committed(
        val outputRelativePath: String,
        val outputDisplayName: String,
        val outputUri: String?,
        val sidecarRelativePath: String?,
        val sidecarFailureReason: String?,
    ) : CommitOutcome()

    data class Skipped(val reason: String) : CommitOutcome()

    data class Failed(val reason: String) : CommitOutcome()
}

/**
 * Commits a converted audio file (and its optional `.lrc` sidecar) to a [TreeSink] following
 * [policy]. Decisions the Python bridge already made from `existingNames` are trusted for the
 * *name*; this class only enforces the write semantics:
 *
 *  - OVERWRITE: only files predating this queue can be replaced. Batch collisions are numbered
 *    before writing. Existing audio is replaced in place via [TreeSink.overwriteFile]. If the
 *    provider refuses or the write fails, the track fails with an explicit reason. It never
 *    falls back to a renamed file. (A target that vanished after enumeration is created fresh.)
 *  - RENAME: the bridge already picked a free name. A target that unexpectedly exists anyway is
 *    an error—never a silent overwrite. If the provider itself auto-renames a created file, the
 *    actual name is reported back and the sidecar follows it.
 *  - SKIP: the bridge returns `skipped` for existing targets; if a target appears between the
 *    bridge call and the write (race), the created document is deleted and the track is skipped.
 *
 * A sidecar whose target exists is only overwritten under OVERWRITE; under RENAME/SKIP the whole
 * commit fails *before* the audio is written, so the audio/sidecar pair is never inconsistent.
 */
internal class OutputCommitter(
    private val sink: TreeSink,
    private val policy: ConflictPolicy,
    reservedOutputs: Set<String> = emptySet(),
) {
    // One committer per run. Keep these separate from the provider's pre-existing files.
    private val claimed = sortedSetOf(String.CASE_INSENSITIVE_ORDER).apply {
        for (path in reservedOutputs) {
            add(path)
            val lyric = FileNames.sidecarPathFor(path)
            if (lyric in sink.existingNames) add(lyric)
        }
    }

    private fun batchPath(requested: String, withLyrics: Boolean): String {
        fun taken(path: String, includeExisting: Boolean): Boolean =
            path in claimed || (includeExisting && path in sink.existingNames)

        var path = requested
        var counter = 0
        // A generated suffix must never overwrite an unrelated existing numbered file.
        while (taken(path, counter > 0) ||
            (withLyrics && taken(FileNames.sidecarPathFor(path), counter > 0))
        ) {
            path = FileNames.numberedPath(requested, ++counter)
        }
        return path
    }

    fun commit(plan: CommitPlan): CommitOutcome {
        val requested = FileNames.normalizeRelativePath(plan.outputRelPath)
            ?: return CommitOutcome.Failed("bridge 返回了非法输出路径：${plan.outputRelPath}")

        val hasSidecarRel = plan.sidecarRelPath != null
        val hasSidecarFile = plan.sidecarFile != null
        if (hasSidecarRel != hasSidecarFile) {
            return CommitOutcome.Failed("bridge 返回的歌词路径与本地文件信息不完整")
        }
        var sidecarRel: String? = null
        if (plan.sidecarRelPath != null) {
            val normalized = FileNames.normalizeRelativePath(plan.sidecarRelPath)
                ?: return CommitOutcome.Failed("bridge 返回了非法歌词路径：${plan.sidecarRelPath}")
            if (!FileNames.isSidecarFor(requested, normalized)) {
                return CommitOutcome.Failed("歌词路径与音频输出不一致：$normalized")
            }
            val file = plan.sidecarFile!!
            if (!file.isFile) {
                return CommitOutcome.Failed("bridge 返回的歌词本地文件不存在：${file.absolutePath}")
            }
            sidecarRel = normalized
        }

        val existing = sink.existingNames
        val audioRel = if (policy == ConflictPolicy.OVERWRITE) batchPath(requested, hasSidecarRel) else requested
        val audioExists = audioRel in existing
        if (audioExists) {
            when (policy) {
                ConflictPolicy.SKIP -> return CommitOutcome.Skipped("目标已存在，按设置跳过")
                ConflictPolicy.RENAME -> return CommitOutcome.Failed(
                    "目标音频已存在，但冲突策略为 RENAME，未覆盖：$audioRel"
                )
                ConflictPolicy.OVERWRITE -> Unit
            }
        }
        if (sidecarRel != null && sidecarRel in existing && policy != ConflictPolicy.OVERWRITE) {
            return CommitOutcome.Failed("歌词文件目标已存在，按 ${policy.name} 策略不会覆盖：$sidecarRel")
        }

        // ---- audio ----
        val overwriteRequested = policy == ConflictPolicy.OVERWRITE && audioExists
        var audioWrite = if (overwriteRequested) {
            sink.overwriteFile(audioRel, plan.mimeType, plan.localFile)
        } else {
            sink.createFile(audioRel, plan.mimeType, plan.localFile)
        }
        if (audioWrite is SinkResult.Missing) {
            if (overwriteRequested) {
                // The target was deleted after enumeration: creating it fresh is still an
                // overwrite of "nothing" and keeps the requested name.
                audioWrite = sink.createFile(audioRel, plan.mimeType, plan.localFile)
            } else {
                return CommitOutcome.Failed("写入音频失败：${audioWrite.reason}")
            }
        }
        val committed = when (audioWrite) {
            is SinkResult.Success -> audioWrite
            is SinkResult.Failure -> return CommitOutcome.Failed("写入音频失败：${audioWrite.reason}")
            is SinkResult.Missing -> return CommitOutcome.Failed("写入音频失败：${audioWrite.reason}")
        }
        val actualAudioRel = FileNames.normalizeRelativePath(committed.actualRelativePath)
            ?: return CommitOutcome.Failed("文件提供方返回了非法音频路径：${committed.actualRelativePath}")

        if (policy == ConflictPolicy.SKIP && actualAudioRel != audioRel) {
            // A concurrent writer took the name between the bridge decision and createDocument;
            // the provider auto-renamed our file. SKIP must not add a new file.
            return if (sink.deleteFile(actualAudioRel)) {
                CommitOutcome.Skipped("目标已存在，按设置跳过")
            } else {
                CommitOutcome.Failed("目标已存在，无法清理自动改名的副本：$actualAudioRel")
            }
        }
        existing.add(actualAudioRel)
        claimed.add(actualAudioRel)

        // ---- sidecar ----
        var sidecarFailure: String? = null
        var committedSidecar: String? = null
        if (sidecarRel != null) {
            // If the provider adjusted the audio name, the sidecar must follow the actual name
            // to stay a same-stem sibling (the bridge always names it from the audio path).
            val effectiveSidecar = FileNames.sidecarPathFor(actualAudioRel)
            when (val outcome = commitSidecar(effectiveSidecar, plan.sidecarFile!!)) {
                is SidecarOutcome.Written -> {
                    committedSidecar = outcome.relPath
                    existing.add(outcome.relPath)
                    claimed.add(outcome.relPath)
                }
                is SidecarOutcome.Failed -> sidecarFailure = outcome.reason
            }
        }

        return CommitOutcome.Committed(
            outputRelativePath = actualAudioRel,
            outputDisplayName = FileNames.fileName(actualAudioRel),
            outputUri = committed.documentUri,
            sidecarRelativePath = committedSidecar,
            sidecarFailureReason = sidecarFailure,
        )
    }

    private sealed class SidecarOutcome {
        data class Written(val relPath: String) : SidecarOutcome()
        data class Failed(val reason: String) : SidecarOutcome()
    }

    private fun commitSidecar(relPath: String, file: File): SidecarOutcome {
        // A provider may rename the audio to a stem already used by another format.
        if (relPath in claimed) return SidecarOutcome.Failed("同批歌词已存在，未覆盖：$relPath")
        val existing = sink.existingNames
        val exists = relPath in existing
        val mime = FileNames.mimeTypeFor(relPath)
        var write: SinkResult = if (policy == ConflictPolicy.OVERWRITE && exists) {
            sink.overwriteFile(relPath, mime, file)
        } else {
            sink.createFile(relPath, mime, file)
        }
        if (write is SinkResult.Missing && exists) {
            write = sink.createFile(relPath, mime, file)
        }
        return when (write) {
            is SinkResult.Success -> {
                val actual = FileNames.normalizeRelativePath(write.actualRelativePath)
                when {
                    actual == null -> SidecarOutcome.Failed("文件提供方返回了非法歌词路径：${write.actualRelativePath}")
                    actual != relPath -> {
                        // A renamed .lrc no longer matches the audio stem; drop it rather than
                        // leave an orphan. The audio itself was written successfully.
                        val deleted = runCatching { sink.deleteFile(actual) }.getOrDefault(false)
                        SidecarOutcome.Failed(
                            "文件提供方将歌词文件名改为 ${FileNames.fileName(actual)}，已放弃写入" +
                                if (deleted) "" else "（清理未完成）"
                        )
                    }
                    else -> SidecarOutcome.Written(actual)
                }
            }
            is SinkResult.Missing -> SidecarOutcome.Failed("写入歌词失败：${write.reason}")
            is SinkResult.Failure -> SidecarOutcome.Failed("写入歌词失败：${write.reason}")
        }
    }
}
