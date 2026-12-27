package com.ncmconverter.backend

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/** Records bridge requests and lets each test decide how to answer. */
internal class FakeBridge : NcmBridge {
    val requests: MutableList<JSONObject> = ArrayList()
    var convertCalls: Int = 0
        private set
    var onConvert: (JSONObject) -> String = { error("FakeBridge.onConvert not configured") }
    var onPreview: (String, String) -> String = { _, _ -> error("FakeBridge.onPreview not configured") }

    override fun convert(requestJson: String): String {
        convertCalls++
        val request = JSONObject(requestJson)
        requests.add(request)
        return onConvert(request)
    }

    override fun previewNcm(path: String, coverOut: String): String = onPreview(path, coverOut)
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
): TrackInput = TrackInput(id, displayName, relativeDir, sizeBytes, hasLyric)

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

internal fun formatLocale(bytes: Long): String =
    String.format(Locale.US, "%.1f MiB", bytes / (1024.0 * 1024.0))
