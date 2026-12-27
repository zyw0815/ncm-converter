package com.ncmconverter.backend

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Decoded `convert()` response from `ncm_bridge.py`.
 *
 * For [TrackStatus.OK] / [TrackStatus.PARTIAL], [outputPath] and [outputRelPath] are the local
 * staged output and the `/`-separated relative path inside the output tree.
 *
 * For WAV conversions (`toWav = true` in the request) the bridge does not produce the WAV file
 * itself: [outputRelPath] is the final `.wav` relative path (resolved against `.wav` + `.lrc`
 * conflicts), [sidecarRelPath] / [sidecarPath] describe the sidecar `.lrc` that the bridge wrote
 * into the local output directory, and [wavSourcePath] points at the local FLAC/MP3 file that the
 * Android decoder must turn into PCM WAV. [outputPath] is empty in that mode.
 */
internal data class BridgeConvertResponse(
    val status: TrackStatus,
    val rawStatus: String,
    val reason: String,
    val title: String,
    val artist: String,
    val album: String,
    val format: String,
    val special: Boolean,
    val passthrough: Boolean,
    val outputPath: String?,
    val outputRelPath: String?,
    val sidecarPath: String?,
    val sidecarRelPath: String?,
    val wavSourcePath: String? = null,
)

/** Decoded `preview_ncm()` response. */
internal sealed class BridgePreviewResult {
    data class Ok(
        val title: String,
        val artists: List<String>,
        val album: String,
        val format: String,
        val coverPath: String,
    ) : BridgePreviewResult()

    data class NeedMore(val required: Long) : BridgePreviewResult()

    data class Error(val reason: String) : BridgePreviewResult()
}

/** Decoded `lyrics_plan()` response. */
internal sealed class BridgeLyricsPlanResult {
    data class Ok(val items: List<LyricsPlanItem>) : BridgeLyricsPlanResult()

    /** The input is not a valid ID / NetEase share URL for the selected kind. */
    object InvalidInput : BridgeLyricsPlanResult()

    data class Failed(val reason: String) : BridgeLyricsPlanResult()
}

/** Decoded `lyrics_fetch()` response. */
internal sealed class BridgeLyricsFetchResult {
    data class Ok(val lyrics: String) : BridgeLyricsFetchResult()

    /** NetEase returned an empty lyric for this song. */
    object Missing : BridgeLyricsFetchResult()

    data class Failed(val reason: String) : BridgeLyricsFetchResult()
}

/**
 * Pure JSON wire protocol between Kotlin and `ncm_bridge.py` (contract:
 * `docs/plans/2026-12-27-android-backend.md`, section "Python bridge"). No Android dependencies,
 * so it can be verified with plain JVM tests.
 */
internal val ConflictPolicy.bridgeValue: String
    get() = when (this) {
        ConflictPolicy.OVERWRITE -> "overwrite"
        ConflictPolicy.RENAME -> "rename"
        ConflictPolicy.SKIP -> "skip"
    }

internal val LyricsMode.bridgeValue: String
    get() = when (this) {
        LyricsMode.EMBED -> "embed"
        LyricsMode.SIDECAR -> "sidecar"
    }

internal object BridgeProtocol {
    /** Builds the JSON request accepted by `ncm_bridge.convert`. Field set is fixed by contract. */
    fun buildRequestJson(
        sourcePath: String,
        outDir: String,
        template: String,
        conflict: String,
        baseRelDir: String,
        existingNames: Collection<String>,
        embedLyrics: Boolean,
        lyricsMode: String,
        toWav: Boolean = false,
    ): String {
        val json = JSONObject()
        json.put("sourcePath", sourcePath)
        json.put("outDir", outDir)
        json.put("template", template)
        json.put("conflict", conflict)
        json.put("baseRelDir", baseRelDir)
        json.put("existingNames", JSONArray(existingNames.sorted()))
        json.put("embedLyrics", embedLyrics)
        json.put("lyricsMode", lyricsMode)
        json.put("toWav", toWav)
        return json.toString()
    }

    /**
     * Parses a `convert()` response. Returns `null` only when the payload is not a JSON object at
     * all (transport corruption); unknown statuses become [TrackStatus.FAILED] with an explanatory
     * reason instead of throwing.
     */
    fun parseConvert(json: String): BridgeConvertResponse? {
        val obj = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return null
        }
        val rawStatus = obj.stringOrEmpty("status")
        val mapped = TrackStatus.fromBridge(rawStatus)
        val status = mapped ?: TrackStatus.FAILED
        var reason = obj.stringOrEmpty("reason")
        if (mapped == null) {
            val note = if (rawStatus.isEmpty()) "bridge 响应缺少 status" else "bridge 返回未知状态：$rawStatus"
            reason = joinReasons(reason, note)
        }
        return BridgeConvertResponse(
            status = status,
            rawStatus = rawStatus,
            reason = reason,
            title = obj.stringOrEmpty("title"),
            artist = obj.stringOrEmpty("artist"),
            album = obj.stringOrEmpty("album"),
            format = obj.stringOrEmpty("fmt"),
            special = obj.optBoolean("special", false),
            passthrough = obj.optBoolean("passthrough", false),
            outputPath = obj.nullableString("outputPath"),
            outputRelPath = obj.nullableString("outputRelPath"),
            sidecarPath = obj.nullableString("sidecarPath"),
            sidecarRelPath = obj.nullableString("sidecarRelPath"),
            wavSourcePath = obj.nullableString("wavSourcePath"),
        )
    }

    /** Builds the JSON array passed to `sort_title_indices(titles_json)`. */
    fun buildSortRequestJson(titles: List<String>): String {
        val array = JSONArray()
        for (title in titles) array.put(title)
        return array.toString()
    }

    /**
     * Parses `sort_title_indices` (`{"status":"ok","indices":[...]}`). Returns the indices only
     * when they form a valid permutation of `0 until count`; otherwise `null` so the caller can
     * fall back to the original order.
     */
    fun parseSortIndices(json: String, count: Int): List<Int>? {
        val obj = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return null
        }
        if (obj.stringOrEmpty("status") != "ok") return null
        val array = obj.optJSONArray("indices") ?: return null
        if (array.length() != count) return null
        val seen = BooleanArray(count)
        val out = ArrayList<Int>(count)
        for (i in 0 until array.length()) {
            val value = array.optInt(i, -1)
            if (value < 0 || value >= count || seen[value]) return null
            seen[value] = true
            out.add(value)
        }
        return out
    }

    /**
     * Builds the `lyrics_plan()` request. [kind] is `song` or `playlist`. When [validateOnly] is
     * `true` the bridge only parses/validates the input (no playlist or song-detail lookup); it is
     * used to keep the exact invalid-input message even when the destination is unavailable.
     */
    fun buildLyricsPlanJson(
        kind: String,
        input: String,
        existingNames: Collection<String>,
        validateOnly: Boolean = false,
    ): String {
        val json = JSONObject()
        json.put("kind", kind)
        json.put("input", input)
        json.put("existingNames", JSONArray(existingNames.sorted()))
        if (validateOnly) json.put("validateOnly", true)
        return json.toString()
    }

    /** Parses `lyrics_plan()` (`{"status":"ok","items":[{id,filename,skip}]}` / error codes). */
    fun parseLyricsPlan(json: String): BridgeLyricsPlanResult {
        val obj = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return BridgeLyricsPlanResult.Failed("歌词查询服务返回了无效响应")
        }
        return when (val status = obj.stringOrEmpty("status")) {
            "ok" -> {
                val array = obj.optJSONArray("items")
                    ?: return BridgeLyricsPlanResult.Failed("歌词查询服务返回了无效响应")
                val items = ArrayList<LyricsPlanItem>(array.length())
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i)
                        ?: return BridgeLyricsPlanResult.Failed("歌词查询服务返回了无效响应")
                    val id = item.optLong("id", -1L)
                    val filename = item.stringOrEmpty("filename")
                    if (id <= 0L || filename.isEmpty() || filename == "." || filename == ".." ||
                        '/' in filename || '\\' in filename || filename.any { it.code < 0x20 || it.code == 0x7F }
                    ) {
                        return BridgeLyricsPlanResult.Failed("歌词查询服务返回了无效响应")
                    }
                    items.add(LyricsPlanItem(id, filename, item.optBoolean("skip", false)))
                }
                BridgeLyricsPlanResult.Ok(items)
            }
            "error" -> {
                val code = obj.stringOrEmpty("code")
                val reason = obj.stringOrEmpty("reason")
                if (code == "invalid_input") {
                    BridgeLyricsPlanResult.InvalidInput
                } else {
                    BridgeLyricsPlanResult.Failed(reason.ifEmpty { "歌词查询失败" })
                }
            }
            "" -> BridgeLyricsPlanResult.Failed("歌词查询服务返回了无效响应")
            else -> BridgeLyricsPlanResult.Failed("歌词查询服务返回了未知状态：$status")
        }
    }

    /** Parses `lyrics_fetch()` (`{"status":"ok","lyrics":"..."}` / `missing` / `error`). */
    fun parseLyricsFetch(json: String): BridgeLyricsFetchResult {
        val obj = try {
            JSONObject(json)
        } catch (_: JSONException) {
            return BridgeLyricsFetchResult.Failed("歌词服务返回了无效响应")
        }
        return when (val status = obj.stringOrEmpty("status")) {
            "ok" -> {
                val lyrics = obj.stringOrEmpty("lyrics")
                if (lyrics.isEmpty()) BridgeLyricsFetchResult.Missing else BridgeLyricsFetchResult.Ok(lyrics)
            }
            "missing" -> BridgeLyricsFetchResult.Missing
            "error" -> BridgeLyricsFetchResult.Failed(obj.stringOrEmpty("reason").ifEmpty { "歌词获取失败" })
            "" -> BridgeLyricsFetchResult.Failed("歌词服务返回了无效响应")
            else -> BridgeLyricsFetchResult.Failed("歌词服务返回了未知状态：$status")
        }
    }

    /** Parses a `preview_ncm()` response. Malformed payloads become [BridgePreviewResult.Error]. */
    fun parsePreview(json: String): BridgePreviewResult {
        val obj = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return BridgePreviewResult.Error("预览响应不是合法 JSON")
        }
        return when (val status = obj.stringOrEmpty("status")) {
            "ok" -> BridgePreviewResult.Ok(
                title = obj.stringOrEmpty("title"),
                artists = obj.stringList("artists"),
                album = obj.stringOrEmpty("album"),
                format = obj.stringOrEmpty("format").ifEmpty { "?" },
                coverPath = obj.stringOrEmpty("coverPath"),
            )
            "need_more" -> {
                val required = obj.optLong("required", -1L)
                if (required <= 0L) {
                    BridgePreviewResult.Error("need_more 缺少有效的 required")
                } else {
                    BridgePreviewResult.NeedMore(required)
                }
            }
            "error" -> BridgePreviewResult.Error(obj.stringOrEmpty("reason").ifEmpty { "预览失败" })
            "" -> BridgePreviewResult.Error("预览响应缺少 status")
            else -> BridgePreviewResult.Error("未知预览状态：$status")
        }
    }

    private fun JSONObject.stringOrEmpty(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return optString(key, "")
    }

    private fun JSONObject.nullableString(key: String): String? {
        val value = stringOrEmpty(key)
        return value.ifEmpty { null }
    }

    private fun JSONObject.stringList(key: String): List<String> {
        val array: JSONArray = optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            if (array.isNull(i)) continue
            val value = array.optString(i, "")
            if (value.isNotEmpty()) out.add(value)
        }
        return out
    }
}

/** Joins non-blank reason fragments with the desktop separator `；`. */
internal fun joinReasons(vararg parts: String?): String =
    parts.asSequence().mapNotNull { it?.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("；")
