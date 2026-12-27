package com.ncmconverter.backend

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Decoded `convert()` response from `ncm_bridge.py`.
 *
 * For [TrackStatus.OK] / [TrackStatus.PARTIAL], [outputPath] and [outputRelPath] are the local
 * staged output and the `/`-separated relative path inside the output tree.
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
        )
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
