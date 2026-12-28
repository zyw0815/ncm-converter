package com.ncmconverter.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * SharedPreferences persistence for everything the prototype keeps across reloads: settings,
 * theme, recent output folders and conversion history.
 *
 * Queue/task state is intentionally not persisted (the plan only requires settings + history to
 * survive process death). All reads are defensive: malformed values fall back to defaults so a
 * corrupted preference can never crash the app.
 */
class AppPrefs(context: Context) {
    private val prefs = context.applicationContext
        ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadDark(): Boolean = runCatching { prefs.getBoolean(KEY_DARK, false) }.getOrDefault(false)

    fun saveDark(dark: Boolean) {
        runCatching { prefs.edit().putBoolean(KEY_DARK, dark).apply() }
    }

    fun loadSettings(): AppSettings {
        val raw = runCatching { prefs.getString(KEY_SETTINGS, null) }.getOrNull() ?: return AppSettings()
        return runCatching {
            val o = JSONObject(raw)
            AppSettings(
                outputUri = o.optString("outputUri", "").ifBlank { null },
                outputLabel = o.optString("outputLabel", ""),
                template = o.optString("template", DEFAULT_TEMPLATE).ifBlank { DEFAULT_TEMPLATE },
                conflict = ConflictChoice.entries.getOrElse(o.optInt("conflict", 0)) { ConflictChoice.OVERWRITE },
                keepTree = o.optBoolean("keepTree", false),
                lyrics = o.optBoolean("lyrics", true),
                lyricsMode = LyricsPlacement.entries.getOrElse(o.optInt("lyricsMode", 0)) { LyricsPlacement.EMBED },
                wav = o.optBoolean("wav", false),
                deleteSource = o.optBoolean("deleteSource", false),
            )
        }.getOrDefault(AppSettings())
    }

    fun saveSettings(settings: AppSettings) {
        val o = JSONObject()
            .put("outputUri", settings.outputUri ?: "")
            .put("outputLabel", settings.outputLabel)
            .put("template", settings.template)
            .put("conflict", settings.conflict.ordinal)
            .put("keepTree", settings.keepTree)
            .put("lyrics", settings.lyrics)
            .put("lyricsMode", settings.lyricsMode.ordinal)
            .put("wav", settings.wav)
            .put("deleteSource", settings.deleteSource)
        runCatching { prefs.edit().putString(KEY_SETTINGS, o.toString()).apply() }
    }

    fun loadRecents(): List<OutputDir> {
        val raw = runCatching { prefs.getString(KEY_RECENTS, null) }.getOrNull() ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val uri = o.optString("uri", "")
                    if (uri.isBlank()) continue
                    add(OutputDir(uri, o.optString("label", "").ifBlank { labelForTreeUri(android.net.Uri.parse(uri)) }))
                }
            }.take(MAX_RECENTS)
        }.getOrDefault(emptyList())
    }

    fun saveRecents(recents: List<OutputDir>) {
        val arr = JSONArray()
        recents.forEach { dir ->
            arr.put(JSONObject().put("uri", dir.uri).put("label", dir.label))
        }
        runCatching { prefs.edit().putString(KEY_RECENTS, arr.toString()).apply() }
    }

    fun loadLyricsTree(): OutputDir? {
        val raw = runCatching { prefs.getString(KEY_LYRICS_TREE, null) }.getOrNull() ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val uri = o.optString("uri", "")
            if (uri.isBlank()) null
            else OutputDir(uri, o.optString("label", "").ifBlank { labelForTreeUri(android.net.Uri.parse(uri)) })
        }.getOrNull()
    }

    fun saveLyricsTree(dir: OutputDir?) {
        if (dir == null) {
            runCatching { prefs.edit().remove(KEY_LYRICS_TREE).apply() }
            return
        }
        val raw = JSONObject().put("uri", dir.uri).put("label", dir.label).toString()
        runCatching { prefs.edit().putString(KEY_LYRICS_TREE, raw).apply() }
    }

    fun loadHistory(): List<HistoryRecord> {
        val raw = runCatching { prefs.getString(KEY_HISTORY, null) }.getOrNull() ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val timestamp = o.optLong("timestamp", 0L)
                    if (timestamp <= 0L) continue
                    add(
                        HistoryRecord(
                            id = o.optLong("id", timestamp),
                            timestamp = timestamp,
                            processed = o.optInt("processed", 0),
                            stopped = o.optBoolean("stopped", false),
                            ok = o.optInt("ok", 0),
                            partial = o.optInt("partial", 0),
                            skipped = o.optInt("skipped", 0),
                            failed = o.optInt("failed", 0),
                            outputUri = o.optString("outputUri", "").ifBlank { null },
                            outputLabel = o.optString("outputLabel", ""),
                            coverBase64 = o.optString("coverBase64", "").ifBlank { null },
                            lyrics = o.optString("lyrics", ""),
                        )
                    )
                }
            }.take(MAX_HISTORY)
        }.getOrDefault(emptyList())
    }

    fun saveHistory(history: List<HistoryRecord>) {
        val arr = JSONArray()
        history.take(MAX_HISTORY).forEach { h ->
            arr.put(
                JSONObject()
                    .put("id", h.id)
                    .put("timestamp", h.timestamp)
                    .put("processed", h.processed)
                    .put("stopped", h.stopped)
                    .put("ok", h.ok)
                    .put("partial", h.partial)
                    .put("skipped", h.skipped)
                    .put("failed", h.failed)
                    .put("outputUri", h.outputUri ?: "")
                    .put("outputLabel", h.outputLabel)
                    .put("coverBase64", h.coverBase64 ?: "")
                    .put("lyrics", h.lyrics)
            )
        }
        runCatching { prefs.edit().putString(KEY_HISTORY, arr.toString()).apply() }
    }

    companion object {
        private const val PREFS_NAME = "ncm_converter_app"
        private const val KEY_DARK = "dark"
        private const val KEY_SETTINGS = "settings_v1"
        private const val KEY_RECENTS = "recents_v1"
        private const val KEY_HISTORY = "history_v1"
        private const val KEY_LYRICS_TREE = "lyrics_tree_v1"
    }
}
