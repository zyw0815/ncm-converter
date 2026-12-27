package com.ncmconverter.app

import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import com.ncmconverter.backend.ConflictPolicy
import com.ncmconverter.backend.ConversionOptions
import com.ncmconverter.backend.LyricsMode
import com.ncmconverter.backend.SourceTrack
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

const val DEFAULT_TEMPLATE = "{歌手} - {标题}"
const val MAX_TEMPLATE_LENGTH = 100
const val MAX_LYRICS_INPUT = 512
const val MAX_HISTORY = 50
const val MAX_RECENTS = 5
const val LYRICS_INVALID_INPUT = "请输入与所选类型对应的 ID 或网易云分享网址。"
const val LYRICS_NEED_DIR = "请先选择歌词下载目录，建议选择 Music 文件夹。"
const val LYRICS_WAIT_CONVERSION = "请等当前转换结束后再下载。"

/** The four naming presets offered by the prototype's "选择模板" sheet. */
val TEMPLATE_PRESETS = listOf(
    "{歌手} - {标题}",
    "{标题}",
    "{专辑}/{标题}",
    "{歌手}/{专辑}/{标题}",
)

enum class AppScreen { HOME, SETTINGS, HISTORY }

/** UI status of a queue row. */
enum class QueueStatus(val label: String) {
    PENDING("待转"),
    RUNNING("转换中"),
    OK("完成"),
    PARTIAL("部分完成"),
    SKIPPED("跳过"),
    FAILED("失败"),
}

enum class ConflictChoice(val label: String, val note: String) {
    OVERWRITE("覆盖", "用新文件替换旧文件"),
    RENAME("重命名", "自动添加 (1)、(2) 等序号"),
    SKIP("跳过", "保留旧文件，不重复转换"),
}

enum class LyricsPlacement(val label: String) {
    EMBED("内嵌歌词"),
    SIDECAR("外嵌 LRC"),
}

enum class LyricsKind(val label: String) {
    SONG("歌曲"),
    PLAYLIST("公开歌单"),
}

enum class OutputTarget { DRAFT, SAVED }

/** A persisted output folder (SAF tree URI) with its human readable label. */
data class OutputDir(val uri: String, val label: String)

/** Persisted app settings (also used as the edit draft in the settings page). */
data class AppSettings(
    val outputUri: String? = null,
    val outputLabel: String = "",
    val template: String = DEFAULT_TEMPLATE,
    val conflict: ConflictChoice = ConflictChoice.OVERWRITE,
    val keepTree: Boolean = false,
    val lyrics: Boolean = true,
    val lyricsMode: LyricsPlacement = LyricsPlacement.EMBED,
    val wav: Boolean = false,
    val deleteSource: Boolean = false,
)

/** One row of the conversion queue. Immutable so Compose can diff cheaply. */
data class QueueItem(
    val track: SourceTrack,
    val title: String,
    val artist: String,
    val album: String,
    /** Source kind shown in the badge: NCM / MP3 / FLAC. */
    val sourceKind: String,
    /** Audio format inside the source (from NCM metadata / extension), lower-case. */
    val innerFormat: String,
    val cover: ImageBitmap?,
    val coverBytes: ByteArray?,
    val relativeDir: String,
    val status: QueueStatus = QueueStatus.PENDING,
    val reason: String = "",
    val outputPath: String? = null,
    val outputUri: String? = null,
    val outputLabel: String? = null,
    val attempts: Int = 0,
) {
    val id: String get() = track.id
    val displayName: String get() = track.displayName
    val hasLocalLyrics: Boolean get() = track.lyricUri != null
    val sizeBytes: Long get() = track.sizeBytes
    val desc: String
        get() = listOf(artist, album).filter { it.isNotBlank() }.joinToString(" · ")
            .ifBlank { displayName }
}

/** Unit shown as "示例" and templates when the queue is empty (matches the prototype's sample row). */
val PLACEHOLDER_ITEM = QueueItem(
    track = SourceTrack(
        id = "placeholder",
        uri = Uri.EMPTY,
        displayName = "余岸 - 潮汐来信.flac",
        relativeDir = "海边",
    ),
    title = "潮汐来信",
    artist = "余岸",
    album = "日光海面",
    sourceKind = "FLAC",
    innerFormat = "flac",
    cover = null,
    coverBytes = null,
    relativeDir = "海边",
)

/** One finished conversion run persisted in "转换记录". */
data class HistoryRecord(
    val id: Long,
    val timestamp: Long,
    val processed: Int,
    val stopped: Boolean,
    val ok: Int = 0,
    val partial: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val outputUri: String? = null,
    val outputLabel: String = "",
    val coverBase64: String? = null,
    val lyrics: String = "",
) {
    val summary: String get() = buildSummary(ok, partial, skipped, failed)
    val label: String get() = if (stopped) "已停止" else "已完成"
}

/** What a "重试失败 / 开始转换 / 重试此曲" run should pick from the queue. */
data class RetryRequest(val kind: QueueStatus, val trackId: String?)

data class JobState(
    val config: AppSettings,
    val rowIds: List<String>,
    val done: Int = 0,
    val stopping: Boolean = false,
) {
    val total: Int get() = rowIds.size
}

data class ResultIssue(val id: String, val title: String, val reason: String)

data class ResultData(
    val hasErrors: Boolean,
    val summaryText: String,
    val processed: Int,
    val total: Int,
    val issues: List<ResultIssue>,
    val outputUri: String?,
    val outputLabel: String,
    val lyricsMode: String,
    val failedRemaining: Int,
)

/** State of the standalone "下载歌词" task; survives closing/reopening the sheet (like the prototype). */
data class LyricsTaskState(
    val kind: LyricsKind = LyricsKind.SONG,
    val input: String = "",
    val note: String = "",
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val saved: Int = 0,
    val skipped: Int = 0,
    val missing: Int = 0,
    val failed: Int = 0,
)

data class ToastMessage(val id: Long, val text: String)

sealed interface SheetState {
    data class RowMenu(val trackId: String) : SheetState
    data class Info(val trackId: String) : SheetState
    data object ConfirmClear : SheetState
    data object ConfirmDelete : SheetState
    data object Templates : SheetState
    data class OutputChooser(
        val target: OutputTarget,
        val choiceUri: String?,
        val notice: String? = null,
    ) : SheetState
    data class OutputFiles(
        val id: Long,
        val uri: String?,
        val label: String,
        val loading: Boolean = true,
        val files: List<String> = emptyList(),
        val error: String? = null,
    ) : SheetState

    data object DownloadLyrics : SheetState
    data class Result(val data: ResultData) : SheetState
}

/** Whole UI state; a single immutable snapshot drives all screens. */
data class UiState(
    val screen: AppScreen = AppScreen.HOME,
    val dark: Boolean = false,
    val queue: List<QueueItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val managing: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val draft: AppSettings = AppSettings(),
    val recents: List<OutputDir> = emptyList(),
    val history: List<HistoryRecord> = emptyList(),
    val sheet: SheetState? = null,
    val job: JobState? = null,
    val importing: Boolean = false,
    val importingText: String = "",
    val lyrics: LyricsTaskState = LyricsTaskState(),
    val toast: ToastMessage? = null,
    val scrollQueueTick: Long = 0,
    val settingsResetTick: Long = 0,
    /** Persisted SAF tree for standalone lyrics downloads (parent folder; backend writes <tree>/LRC). */
    val lyricsTreeUri: String? = null,
    val lyricsTreeLabel: String = "",
    /** Incremented to ask the UI to launch the system folder picker for the lyrics destination. */
    val lyricsPickRequest: Long = 0,
)

// ---------------------------------------------------------------------------------------------
// Pure helpers shared by the ViewModel and the UI (the prototype's naming / summary logic).
// ---------------------------------------------------------------------------------------------

fun AppSettings.toBackendOptions(): ConversionOptions = ConversionOptions(
    template = template.trim().ifEmpty { DEFAULT_TEMPLATE },
    conflictPolicy = when (conflict) {
        ConflictChoice.OVERWRITE -> ConflictPolicy.OVERWRITE
        ConflictChoice.RENAME -> ConflictPolicy.RENAME
        ConflictChoice.SKIP -> ConflictPolicy.SKIP
    },
    keepDirectoryStructure = keepTree,
    embedLyrics = lyrics,
    lyricsMode = if (wav || lyricsMode == LyricsPlacement.SIDECAR) LyricsMode.SIDECAR else LyricsMode.EMBED,
    toWav = wav,
    deleteSource = deleteSource,
)

private val templateToken = Regex("\\{(歌手|标题|专辑)\\}")

/** Output suffix of one item for the current settings (mirrors the prototype's `outputName`). */
fun outputSuffix(item: QueueItem, cfg: AppSettings): String = when {
    cfg.wav -> "wav"
    item.sourceKind == "MP3" -> "mp3"
    item.sourceKind == "FLAC" -> "flac"
    item.sourceKind == "NCM" -> if (item.innerFormat == "mp3") "mp3" else "flac"
    else -> item.innerFormat.ifBlank { "flac" }
}

/** Preview of the output file name for one item; purely for the UI (backend decides the real name). */
fun outputName(item: QueueItem, cfg: AppSettings): String {
    val fields = mapOf(
        "歌手" to item.artist.ifBlank { "未知歌手" },
        "标题" to item.title,
        "专辑" to item.album.ifBlank { "未知专辑" },
    )
    val template = cfg.template.trim().ifEmpty { DEFAULT_TEMPLATE }
    val path = templateToken.replace(template) { m -> fields[m.groupValues[1]]!!.replace("/", "_") }
    val dir = if (cfg.keepTree && item.relativeDir.isNotBlank()) item.relativeDir.trim('/') + "/" else ""
    return dir + path + "." + outputSuffix(item, cfg)
}

/** "关闭" / "内嵌歌词" / "外嵌 LRC" as shown on the result sheet and in history. */
fun lyricsModeLabel(cfg: AppSettings): String = when {
    !cfg.lyrics -> "关闭"
    cfg.wav || cfg.lyricsMode == LyricsPlacement.SIDECAR -> "外嵌 LRC"
    else -> "内嵌歌词"
}

/**
 * Destination label for the standalone lyrics sheet: the backend writes into `<selected>/LRC/`,
 * unless the user picked an `LRC` folder itself (then it writes directly into it).
 */
fun lyricsDestinationLabel(treeLabel: String): String {
    val label = treeLabel.ifBlank { "已选择文件夹" }
    val last = label.substringAfterLast(" / ").trim()
    return if (last.equals("LRC", ignoreCase = true)) label else "$label / LRC"
}

/** Non-zero status counts joined with " · " (e.g. "完成 5", "完成 3 · 失败 1"). */
fun buildSummary(ok: Int, partial: Int, skipped: Int, failed: Int): String = buildList {
    if (ok > 0) add("完成 $ok")
    if (partial > 0) add("部分完成 $partial")
    if (skipped > 0) add("跳过 $skipped")
    if (failed > 0) add("失败 $failed")
}.joinToString(" · ")

/** Row title used by the row menu / info sheet: real title, falling back to the file name. */
fun QueueItem.displayTitle(): String = title.ifBlank { displayName }

/**
 * Status line of the info sheet: "待转：准备添加歌词", "失败：原因", "完成：已嵌入歌词", ...
 * Mirrors the prototype's `inspect()`.
 */
fun stateDescription(item: QueueItem, settings: AppSettings): String {
    val extra = when {
        item.status == QueueStatus.PENDING && settings.lyrics && item.hasLocalLyrics -> "准备添加歌词"
        item.status == QueueStatus.RUNNING -> ""
        else -> item.reason
    }
    return if (extra.isNotEmpty()) "${item.status.label}：$extra" else item.status.label
}

/** "0.0 MB" style size for the info sheet; small files fall back to KB so the synthetic fixtures read well. */
fun sizeLabel(sizeBytes: Long): String = when {
    sizeBytes <= 0L -> "未知"
    sizeBytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", sizeBytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", sizeBytes / 1048576.0)
}

private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm")

fun historyTimeLabel(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(timestamp).atZone(zone).format(timeFormatter)

/** "今天" / "昨天" / "12月27日" / "2025年12月27日" grouping label. */
fun historyDayLabel(timestamp: Long, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
    val date: LocalDate = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
    val today: LocalDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when {
        date == today -> "今天"
        date == today.minusDays(1) -> "昨天"
        date.year == today.year -> "${date.monthValue}月${date.dayOfMonth}日"
        else -> "${date.year}年${date.monthValue}月${date.dayOfMonth}日"
    }
}

/** Best-effort human label for a SAF tree URI (e.g. "Music / NCMOut"). */
fun labelForTreeUri(uri: Uri): String {
    val docId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }
        .getOrNull()
        ?: uri.lastPathSegment?.substringAfterLast("/tree/")?.let(Uri::decode)
        ?: return "已选择文件夹"
    val raw = docId.substringAfter(':', docId)
    val cleaned = raw.removePrefix("/storage/emulated/0/").trim('/')
    val parts = cleaned.split('/').filter { it.isNotBlank() }
    return when {
        parts.isNotEmpty() -> parts.joinToString(" / ")
        docId.startsWith("primary:") -> "内部存储"
        docId.startsWith("raw:") -> "内部存储"
        docId.startsWith("msd:") -> "内部存储"
        else -> "已选择文件夹"
    }
}

/** Inserts/moves [dir] to the front of the recent-output list, capped at [MAX_RECENTS]. */
fun addRecent(recents: List<OutputDir>, dir: OutputDir): List<OutputDir> =
    (listOf(dir) + recents.filter { it.uri != dir.uri }).take(MAX_RECENTS)

/** Rows of the "选择输出目录" sheet: recent folders plus the current selection if it is not listed yet. */
fun outputChoices(recents: List<OutputDir>, current: AppSettings): List<OutputDir> = buildList {
    addAll(recents)
    val uri = current.outputUri
    if (uri != null && none { it.uri == uri }) {
        add(OutputDir(uri, current.outputLabel.ifBlank { runCatching { labelForTreeUri(Uri.parse(uri)) }.getOrDefault("已选择文件夹") }))
    }
}
