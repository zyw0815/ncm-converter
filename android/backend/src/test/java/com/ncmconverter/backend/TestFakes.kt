package com.ncmconverter.backend

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/** Records bridge requests and lets each test decide how to answer. */
internal class FakeBridge : NcmBridge {
    val requests: MutableList<JSONObject> = ArrayList()
    val sortRequests: MutableList<String> = ArrayList()
    val lyricsPlanRequests: MutableList<JSONObject> = ArrayList()
    val lyricsFetchIds: MutableList<Long> = ArrayList()
    var convertCalls: Int = 0
        private set
    var onConvert: (JSONObject) -> String = { error("FakeBridge.onConvert not configured") }
    var onPreview: (String, String) -> String = { _, _ -> error("FakeBridge.onPreview not configured") }
    var onSort: (String) -> String = { error("FakeBridge.onSort not configured") }
    var onLyricsPlan: (JSONObject) -> String = { error("FakeBridge.onLyricsPlan not configured") }
    var onLyricsFetch: (Long) -> String = { error("FakeBridge.onLyricsFetch not configured") }

    override fun convert(requestJson: String): String {
        convertCalls++
        val request = JSONObject(requestJson)
        requests.add(request)
        return onConvert(request)
    }

    override fun previewNcm(path: String, coverOut: String): String = onPreview(path, coverOut)

    override fun sortTitleIndices(titlesJson: String): String {
        sortRequests.add(titlesJson)
        return onSort(titlesJson)
    }

    override fun lyricsPlan(requestJson: String): String {
        val request = JSONObject(requestJson)
        lyricsPlanRequests.add(request)
        return onLyricsPlan(request)
    }

    override fun lyricsFetch(songId: Long): String {
        lyricsFetchIds.add(songId)
        return onLyricsFetch(songId)
    }
}

internal class FakeStager(
    private val contents: Map<String, ByteArray> = emptyMap(),
    var failFor: Set<String> = emptySet(),
    var lyricErrorFor: Set<String> = emptySet(),
    var lyricContent: Map<String, String> = emptyMap(),
    var onStage: ((TrackInput) -> Unit)? = null,
) : TrackStager {
    val stagedAudio: MutableList<Pair<String, String>> = ArrayList()
    val stagedLyrics: MutableList<Pair<String, String>> = ArrayList()

    override fun stage(track: TrackInput, audioTarget: File, lyricTarget: File?): StageResult {
        onStage?.invoke(track)
        if (track.id in failFor) throw IOException("permission denied by provider")
        audioTarget.writeBytes(contents[track.id] ?: "audio:${track.displayName}".toByteArray())
        stagedAudio.add(track.id to audioTarget.name)
        if (lyricTarget != null && track.hasLyric) {
            if (track.id in lyricErrorFor) {
                return StageResult(lyricError = "歌词文件暂存失败：IOException")
            }
            lyricTarget.writeText(lyricContent[track.id] ?: "[00:00.00]la")
            stagedLyrics.add(track.id to lyricTarget.name)
        }
        return StageResult()
    }
}

/**
 * In-memory [TreeSink]. `existingNames` can be seeded with pre-existing files; [files] holds the
 * bytes written by the backend. The failure switches let tests simulate providers that refuse
 * writes, auto-rename creates, or lose files between enumeration and commit.
 */
internal class FakeTreeSink(
    initialNames: Collection<String> = emptyList(),
    var autoRenameOnCreateConflict: Boolean = false,
    var failCreateNames: MutableSet<String> = mutableSetOf(),
    var failOverwriteNames: MutableSet<String> = mutableSetOf(),
    var overwriteMissingNames: MutableSet<String> = mutableSetOf(),
    var adjustCreatedName: ((String) -> String?)? = null,
    var onWrite: ((String) -> Unit)? = null,
) : TreeSink {
    override val existingNames: MutableSet<String> = LinkedHashSet(initialNames)
    val files: MutableMap<String, ByteArray> = LinkedHashMap()
    val created: MutableList<String> = ArrayList()
    val overwritten: MutableList<String> = ArrayList()
    val deleted: MutableList<String> = ArrayList()
    val createdMimeTypes: MutableMap<String, String> = LinkedHashMap()
    val overwrittenMimeTypes: MutableMap<String, String> = LinkedHashMap()
    var createCalls: Int = 0
        private set
    var overwriteCalls: Int = 0
        private set

    override fun createFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult {
        createCalls++
        created.add(relativePath)
        createdMimeTypes[relativePath] = mimeType
        onWrite?.invoke(relativePath)
        if (relativePath in failCreateNames) {
            return SinkResult.Failure("fake create failure for $relativePath")
        }
        adjustCreatedName?.invoke(relativePath)?.let { adjusted ->
            write(adjusted, sourceFile)
            return SinkResult.Success(adjusted, "content://fake/tree/$adjusted")
        }
        if (relativePath in existingNames) {
            if (!autoRenameOnCreateConflict) {
                return SinkResult.Failure("fake: target already exists: $relativePath")
            }
            val renamed = nextFreeName(relativePath)
            write(renamed, sourceFile)
            return SinkResult.Success(renamed, "content://fake/tree/$renamed")
        }
        write(relativePath, sourceFile)
        return SinkResult.Success(relativePath, "content://fake/tree/$relativePath")
    }

    override fun overwriteFile(relativePath: String, mimeType: String, sourceFile: File): SinkResult {
        overwriteCalls++
        overwritten.add(relativePath)
        overwrittenMimeTypes[relativePath] = mimeType
        if (relativePath in overwriteMissingNames || relativePath !in existingNames) {
            // Simulate a target that vanished after enumeration: stale cache entry removed.
            existingNames.remove(relativePath)
            return SinkResult.Missing("fake: missing $relativePath")
        }
        if (relativePath in failOverwriteNames) {
            return SinkResult.Failure("无法覆盖已有文件（provider 不支持 openOutputStream(\"wt\") 或无法打开）：$relativePath")
        }
        write(relativePath, sourceFile)
        return SinkResult.Success(relativePath, "content://fake/tree/$relativePath")
    }

    override fun deleteFile(relativePath: String): Boolean {
        deleted.add(relativePath)
        files.remove(relativePath)
        return existingNames.remove(relativePath)
    }

    private fun write(relativePath: String, sourceFile: File) {
        files[relativePath] = sourceFile.readBytes()
        existingNames.add(relativePath)
    }

    private fun nextFreeName(relativePath: String): String {
        val dir = FileNames.parentDir(relativePath)
        val name = FileNames.fileName(relativePath)
        val stem = FileNames.stemOf(name)
        val ext = if (name.contains('.')) name.substring(name.lastIndexOf('.')) else ""
        for (i in 1..999) {
            val candidate = FileNames.join(dir, "$stem ($i)$ext")
            if (candidate !in existingNames) return candidate
        }
        error("no free name for $relativePath")
    }

    fun content(name: String): String = files[name]?.toString(Charsets.UTF_8) ?: error("no content for $name")
}

internal fun jsonStringSet(array: JSONArray): Set<String> {
    val out = LinkedHashSet<String>()
    for (i in 0 until array.length()) out.add(array.getString(i))
    return out
}

internal fun input(
    id: String,
    displayName: String = "song.ncm",
    relativeDir: String = "Album",
    sizeBytes: Long = 100L,
    hasLyric: Boolean = false,
): TrackInput = TrackInput(id, displayName, relativeDir, sizeBytes, if (hasLyric) "lyric:$id" else null)

/**
 * Minimal stand-in for the Python bridge's conflict logic: picks `song.flac` (or
 * `<baseRelDir>/song.flac`), applies the requested policy against `existingNames`, writes the
 * output (and optional `song.lrc` sidecar) under `outDir`, and returns the contract JSON.
 */
internal fun defaultConvertResponse(
    request: JSONObject,
    status: String = "ok",
    reason: String = "converted",
    baseName: String = "song",
    format: String = "flac",
    sidecar: Boolean = false,
    title: String = "Song",
    artist: String = "Artist",
    album: String = "Album",
    special: Boolean = false,
    extra: (JSONObject) -> Unit = {},
): String {
    val outDir = File(request.getString("outDir"))
    val baseRelDir = request.optString("baseRelDir", "")
    val existing = jsonStringSet(request.getJSONArray("existingNames"))
    val policy = request.optString("conflict", "rename")
    val ext = if (format == "mp3") "mp3" else format
    var rel = FileNames.join(baseRelDir, "$baseName.$ext")
    if (rel in existing) {
        when (policy) {
            "skip" -> {
                val skipped = JSONObject()
                skipped.put("status", "skipped")
                skipped.put("reason", "目标已存在，按设置跳过")
                skipped.put("title", title)
                skipped.put("artist", artist)
                skipped.put("album", album)
                skipped.put("fmt", format)
                skipped.put("special", false)
                skipped.put("passthrough", false)
                skipped.put("outputPath", "")
                skipped.put("outputRelPath", "")
                skipped.put("sidecarPath", JSONObject.NULL)
                skipped.put("sidecarRelPath", JSONObject.NULL)
                return skipped.toString()
            }
            "overwrite" -> Unit
            else -> {
                var i = 1
                while (true) {
                    val candidate = FileNames.join(baseRelDir, "$baseName ($i).$ext")
                    if (candidate !in existing) {
                        rel = candidate
                        break
                    }
                    i++
                }
            }
        }
    }
    val audioFile = File(outDir, rel)
    audioFile.parentFile?.mkdirs()
    audioFile.writeText("audio-bytes:$rel")
    var sidecarPath: String? = null
    var sidecarRel: String? = null
    if (sidecar) {
        val lrcRel = FileNames.sidecarPathFor(rel)
        val lrcFile = File(outDir, lrcRel)
        lrcFile.parentFile?.mkdirs()
        lrcFile.writeText("[00:00.00]lyric-for-${"$baseName.$ext"}")
        sidecarPath = lrcFile.absolutePath
        sidecarRel = lrcRel
    }
    val response = JSONObject()
    response.put("status", status)
    response.put("reason", reason)
    response.put("title", title)
    response.put("artist", artist)
    response.put("album", album)
    response.put("fmt", format)
    response.put("special", special)
    response.put("passthrough", false)
    response.put("outputPath", audioFile.absolutePath)
    response.put("outputRelPath", rel)
    response.put("sidecarPath", sidecarPath ?: JSONObject.NULL)
    response.put("sidecarRelPath", sidecarRel ?: JSONObject.NULL)
    extra(response)
    return response.toString()
}

internal fun failedResponse(reason: String = "文件损坏或格式异常"): String {
    val response = JSONObject()
    response.put("status", "failed")
    response.put("reason", reason)
    response.put("title", "")
    response.put("artist", "")
    response.put("album", "")
    response.put("fmt", "")
    response.put("special", false)
    response.put("passthrough", false)
    response.put("outputPath", "")
    response.put("outputRelPath", "")
    response.put("sidecarPath", JSONObject.NULL)
    response.put("sidecarRelPath", JSONObject.NULL)
    return response.toString()
}

/**
 * Stand-in for the bridge's WAV mode (`toWav=true`): resolves the `.wav` target (and `.lrc`
 * sidecar when [sidecarText] is non-null) against `existingNames` with the same conflict rules as
 * `ncm_bridge._convert_wav_request`, writes a hidden decode source plus the local sidecar into
 * `outDir`, and returns the contract JSON including `wavSourcePath`.
 */
internal fun defaultWavConvertResponse(
    request: JSONObject,
    baseName: String = "song",
    format: String = "flac",
    sidecarText: String? = "[00:00.00]la",
    title: String = "Song",
    artist: String = "Artist",
    album: String = "Album",
    reason: String = "已转换为 WAV",
): String {
    val outDir = File(request.getString("outDir"))
    val baseRelDir = request.optString("baseRelDir", "")
    val existing = jsonStringSet(request.getJSONArray("existingNames"))
    val policy = request.optString("conflict", "rename")
    val baseRel = FileNames.join(baseRelDir, "$baseName.wav")
    val hasSidecar = sidecarText != null

    fun sidecarFor(rel: String): String = FileNames.sidecarPathFor(rel)

    fun free(candidate: String): Boolean =
        candidate !in existing && (!hasSidecar || sidecarFor(candidate) !in existing)

    fun candidate(i: Int): String =
        if (i == 0) baseRel else FileNames.join(baseRelDir, "$baseName ($i).wav")

    val targetRel: String? = when (policy) {
        "skip" -> if (free(baseRel)) baseRel else null
        "overwrite" -> baseRel
        else -> (0..999).firstOrNull { free(candidate(it)) }?.let { candidate(it) }
    }
    if (targetRel == null) {
        val skipped = JSONObject()
        skipped.put("status", "skipped")
        skipped.put("reason", "目标已存在，按设置跳过")
        skipped.put("title", title)
        skipped.put("artist", artist)
        skipped.put("album", album)
        skipped.put("fmt", "wav")
        skipped.put("special", false)
        skipped.put("passthrough", false)
        skipped.put("outputPath", "")
        skipped.put("outputRelPath", "")
        skipped.put("sidecarPath", JSONObject.NULL)
        skipped.put("sidecarRelPath", JSONObject.NULL)
        skipped.put("wavSourcePath", JSONObject.NULL)
        return skipped.toString()
    }

    val wavSource = File(outDir, ".wavsrc-test.$format")
    wavSource.parentFile?.mkdirs()
    wavSource.writeBytes("wav-source:$format".toByteArray())
    var sidecarPath: String? = null
    var sidecarRel: String? = null
    if (hasSidecar) {
        val lrcRel = sidecarFor(targetRel)
        val lrcFile = File(outDir, lrcRel)
        lrcFile.parentFile?.mkdirs()
        lrcFile.writeText(sidecarText!!)
        sidecarPath = lrcFile.absolutePath
        sidecarRel = lrcRel
    }

    val response = JSONObject()
    response.put("status", "ok")
    response.put("reason", reason + if (hasSidecar) "；已生成歌词文件" else "；未找到歌词")
    response.put("title", title)
    response.put("artist", artist)
    response.put("album", album)
    response.put("fmt", "wav")
    response.put("special", false)
    response.put("passthrough", false)
    response.put("outputPath", "")
    response.put("outputRelPath", targetRel)
    response.put("sidecarPath", sidecarPath ?: JSONObject.NULL)
    response.put("sidecarRelPath", sidecarRel ?: JSONObject.NULL)
    response.put("wavSourcePath", wavSource.absolutePath)
    return response.toString()
}

internal fun failedWavResponse(
    reason: String = "无法解码为 WAV：模拟解码失败",
    title: String = "",
    artist: String = "",
    album: String = "",
): String {
    val response = JSONObject(failedResponse(reason))
    response.put("fmt", "wav")
    response.put("title", title)
    response.put("artist", artist)
    response.put("album", album)
    response.put("wavSourcePath", JSONObject.NULL)
    return response.toString()
}

/** Records WAV transcodes; throws a readable [WavTranscodeException] when configured to fail. */
internal class FakeWavTranscoder(
    var failFor: Set<String> = emptySet(),
    var onTranscode: ((File, File) -> Unit)? = null,
) : WavTranscoder {
    val calls: MutableList<Pair<String, String>> = ArrayList()

    override fun transcode(source: File, target: File) {
        calls.add(source.name to target.name)
        onTranscode?.invoke(source, target)
        if (source.name in failFor) {
            throw WavTranscodeException("无法解码为 WAV：模拟解码失败（${source.name}）")
        }
        target.writeBytes("WAV:${source.name}:${source.length()}".toByteArray())
    }
}

internal fun formatLocale(bytes: Long): String =
    String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
