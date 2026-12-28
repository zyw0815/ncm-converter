package com.ncmconverter.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ncmconverter.backend.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Single state holder for the whole app.
 *
 * - All UI state lives in one immutable [UiState] exposed as a [StateFlow].
 * - Conversion / import / lyrics jobs are launched in [viewModelScope]; their handles are kept so
 *   "停止转换" / "取消下载" / sheet dismissal can cancel them.
 * - The backend owns all conversion, naming, conflict, lyrics and WAV/delete-source logic; this
 *   class only orchestrates, maps results back by `track.id` and manages UI state + persistence.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val backend: NcmBackend = NcmBackend.getInstance(app)
    private val prefs = AppPrefs(app)

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var convertJob: Job? = null
    private var lyricsJob: Job? = null
    private var outputFilesJob: Job? = null
    private var toastJob: Job? = null
    private var toastSeq = 0L
    private var sheetSeq = 0L

    /** In-memory only: the "delete source files" confirmation is required once per app run. */
    private var deleteApproved = false
    private var pendingRetry: RetryRequest? = null

    /** True when the lyrics folder picker was launched by tapping "下载 LRC" (auto-start afterwards). */
    private var pendingLyricsAutoStart = false

    private fun initialState(): UiState {
        val settings = prefs.loadSettings()
        val lyricsTree = prefs.loadLyricsTree()
        return UiState(
            dark = prefs.loadDark(),
            settings = settings,
            draft = settings,
            recents = prefs.loadRecents(),
            history = prefs.loadHistory(),
            lyricsTreeUri = lyricsTree?.uri,
            lyricsTreeLabel = lyricsTree?.label.orEmpty(),
        )
    }

    override fun onCleared() {
        convertJob?.cancel()
        lyricsJob?.cancel()
        outputFilesJob?.cancel()
        toastJob?.cancel()
        super.onCleared()
    }

    // -----------------------------------------------------------------------------------------
    // Toast / sheet plumbing
    // -----------------------------------------------------------------------------------------

    private fun showToast(text: String) {
        toastJob?.cancel()
        val id = ++toastSeq
        _state.update { it.copy(toast = ToastMessage(id, text)) }
        toastJob = viewModelScope.launch {
            delay(2100)
            _state.update { if (it.toast?.id == id) it.copy(toast = null) else it }
        }
    }

    /** Opens a sheet; the prototype clears any visible toast whenever a dialog opens. */
    private fun setSheet(sheet: SheetState?) {
        _state.update { it.copy(sheet = sheet, toast = if (sheet != null) null else it.toast) }
    }

    fun closeSheet() {
        val current = _state.value
        if (current.sheet is SheetState.DownloadLyrics && current.lyrics.running) {
            cancelLyricsDownload()
        }
        if (current.sheet is SheetState.OutputFiles) {
            outputFilesJob?.cancel()
        }
        pendingRetry = null
        _state.update { it.copy(sheet = null) }
    }

    // -----------------------------------------------------------------------------------------
    // Theme / navigation
    // -----------------------------------------------------------------------------------------

    fun toggleTheme() {
        val dark = !_state.value.dark
        prefs.saveDark(dark)
        _state.update { it.copy(dark = dark) }
    }

    fun openSettings() {
        _state.update {
            it.copy(
                screen = AppScreen.SETTINGS,
                draft = it.settings,
                sheet = null,
                toast = null,
            )
        }
    }

    fun openHistory() {
        _state.update { it.copy(screen = AppScreen.HISTORY, sheet = null, toast = null) }
    }

    fun goHome() {
        _state.update { it.copy(screen = AppScreen.HOME, sheet = null, toast = null) }
    }

    /** Handles the system back button; returns true when it was consumed. */
    fun handleBack(): Boolean {
        val s = _state.value
        return when {
            s.sheet != null -> {
                closeSheet()
                true
            }
            s.screen != AppScreen.HOME -> {
                goHome()
                true
            }
            s.managing -> {
                exitManage()
                true
            }
            // Never let the system back button silently abort a running job / download: the
            // backend would discard the in-flight track and the queue is not persisted.
            s.job != null -> {
                showToast("正在转换，请先停止转换")
                true
            }
            s.lyrics.running -> {
                showToast("正在下载歌词，请先取消下载")
                true
            }
            s.importing -> {
                showToast("正在读取歌曲信息，请稍候")
                true
            }
            else -> false
        }
    }

    /** Called by the activity when no system file picker activity is available on the device. */
    fun onPickerUnavailable() {
        if (pendingLyricsAutoStart) {
            pendingLyricsAutoStart = false
            _state.update { it.copy(lyrics = it.lyrics.copy(note = LYRICS_NEED_DIR)) }
        }
        showToast("未找到系统文件选择器")
    }

    // -----------------------------------------------------------------------------------------
    // Import (system file / folder picker results)
    // -----------------------------------------------------------------------------------------

    fun importFileUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val s = _state.value
        if (s.importing || s.job != null) return
        viewModelScope.launch {
            _state.update { it.copy(importing = true, importingText = "正在读取文件信息…", toast = null) }
            try {
                val tracks = backend.importFiles(uris)
                addImportedTracks(tracks)
            } catch (e: CancellationException) {
                _state.update { it.copy(importing = false) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(importing = false, importingText = "") }
                showToast("导入失败：${friendlyError(e, "无法读取所选文件")}")
            }
        }
    }

    fun importTree(treeUri: Uri) {
        val s = _state.value
        if (s.importing || s.job != null) return
        viewModelScope.launch {
            _state.update { it.copy(importing = true, importingText = "正在扫描文件夹…", toast = null) }
            try {
                val tracks = backend.importTree(treeUri)
                addImportedTracks(tracks)
            } catch (e: CancellationException) {
                _state.update { it.copy(importing = false) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(importing = false, importingText = "") }
                showToast("导入失败：${friendlyError(e, "无法读取所选文件夹")}")
            }
        }
    }

    private suspend fun addImportedTracks(all: List<SourceTrack>) {
        val incoming = all.associateBy { it.id }
        // The folder grant may supply a previously missing sibling LRC or relative path.
        _state.update { st ->
            st.copy(queue = st.queue.map { item ->
                val match = incoming[item.id] ?: return@map item
                val dir = item.relativeDir.ifBlank { match.relativeDir }
                val lyric = item.track.lyricUri ?: match.lyricUri
                if (dir == item.relativeDir && lyric == item.track.lyricUri) item
                else item.copy(track = item.track.copy(relativeDir = dir, lyricUri = lyric), relativeDir = dir)
            })
        }
        val existingIds = _state.value.queue.map { it.id }.toSet()
        val fresh = incoming.values.filterNot { it.id in existingIds }
        if (fresh.isEmpty()) {
            _state.update { it.copy(importing = false, importingText = "") }
            if (all.isNotEmpty()) showToast("这些歌曲已在队列中")
            else showToast("未找到 NCM、MP3 或 FLAC 文件")
            return
        }
        _state.update { it.copy(importingText = "正在获取歌曲信息与封面…") }

        // Read previews with a small concurrency cap so large folders stay responsive.
        val previews = ConcurrentHashMap<String, TrackPreview>()
        coroutineScope {
            val gate = Semaphore(4)
            fresh.map { track ->
                async(Dispatchers.Default) {
                    gate.withPermit {
                        val preview = try {
                            backend.queuePreview(track)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                        if (preview != null) previews[track.id] = preview
                    }
                }
            }.awaitAll()
        }

        // Sort only the new batch (existing rows keep their order), using the desktop sort rules.
        val titles = fresh.map { track -> previews[track.id]?.sortTitle ?: track.filenameSortTitle }
        val order = resolveSortOrder(titles)
        val sorted = order.map { fresh[it] }

        val items = sorted.map { track -> buildItem(track, previews[track.id]) }

        _state.update { st ->
            st.copy(
                queue = st.queue + items,
                importing = false,
                importingText = "",
                managing = false,
                selected = emptySet(),
                sheet = null,
                scrollQueueTick = st.scrollQueueTick + 1,
            )
        }
        showToast("已添加 ${items.size} 首歌曲")
    }

    private fun previewTitle(track: SourceTrack, preview: TrackPreview?): String {
        val raw = preview?.title?.trim().orEmpty()
        if (raw.isNotEmpty()) return raw
        return track.displayName.substringBeforeLast('.').ifBlank { track.displayName }
    }

    private suspend fun resolveSortOrder(titles: List<String>): List<Int> {
        val indices = titles.indices.toList()
        val order = try {
            backend.sortTitleIndices(titles)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (order != null && order.size == titles.size && order.all { it in titles.indices } && order.toSet().size == titles.size) {
            return order
        }
        // Fallback when the backend cannot sort (it normally returns the original order instead
        // of throwing): locale-aware collation.
        val collator = java.text.Collator.getInstance(Locale.CHINA)
        return indices.sortedWith(Comparator { a, b -> collator.compare(titles[a], titles[b]) })
    }

    private fun buildItem(track: SourceTrack, preview: TrackPreview?): QueueItem {
        val sourceKind = track.displayName.substringAfterLast('.', "").uppercase(Locale.ROOT).ifBlank { "?" }
        val title = previewTitle(track, preview)
        // Same separator as core/naming.py render_name (", ") so the name preview matches the real output.
        val artist = preview?.artists?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(", ").orEmpty()
        val album = preview?.album?.trim().orEmpty()
        val innerFormat = preview?.format?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return QueueItem(
            track = track,
            title = title,
            artist = artist,
            album = album,
            sourceKind = sourceKind,
            innerFormat = innerFormat,
            coverBytes = preview?.cover,
            relativeDir = track.relativeDir,
        )
    }

    // -----------------------------------------------------------------------------------------
    // Queue management
    // -----------------------------------------------------------------------------------------

    fun toggleManage() {
        val s = _state.value
        if (s.job != null) return
        _state.update { it.copy(managing = !it.managing, selected = emptySet()) }
    }

    fun exitManage() {
        _state.update { it.copy(managing = false, selected = emptySet()) }
    }

    fun togglePick(trackId: String) {
        _state.update { st ->
            if (!st.managing) st
            else st.copy(selected = if (trackId in st.selected) st.selected - trackId else st.selected + trackId)
        }
    }

    fun toggleSelectAll() {
        _state.update { st ->
            if (!st.managing) st
            else st.copy(selected = if (st.selected.size == st.queue.size && st.queue.isNotEmpty()) emptySet() else st.queue.map { it.id }.toSet())
        }
    }

    fun openRowMenu(trackId: String) {
        if (_state.value.job != null) return
        if (_state.value.queue.none { it.id == trackId }) return
        setSheet(SheetState.RowMenu(trackId))
    }

    fun openInfo(trackId: String) {
        if (_state.value.queue.none { it.id == trackId }) return
        setSheet(SheetState.Info(trackId))
    }

    fun requestClear() {
        if (_state.value.job != null) return
        setSheet(SheetState.ConfirmClear)
    }

    fun confirmClear() {
        removeTracks(_state.value.queue.map { it.id }.toSet())
    }

    fun removeTrack(trackId: String) {
        removeTracks(setOf(trackId))
    }

    fun removeSelected() {
        if (_state.value.job != null) return
        removeTracks(_state.value.selected)
    }

    private fun removeTracks(ids: Set<String>) {
        if (ids.isEmpty()) return
        val s = _state.value
        if (s.job != null) return
        val remaining = s.queue.filterNot { it.id in ids }
        val removed = s.queue.size - remaining.size
        pendingRetry = null
        _state.update {
            it.copy(
                queue = remaining,
                selected = emptySet(),
                managing = false,
                sheet = null,
                toast = null,
            )
        }
        showToast("已从队列移除 $removed 首")
    }

    // -----------------------------------------------------------------------------------------
    // Conversion
    // -----------------------------------------------------------------------------------------

    fun startConversion() = begin(QueueStatus.PENDING, null)

    fun retryFailed() = begin(QueueStatus.FAILED, null)

    fun retryTrack(trackId: String) = begin(QueueStatus.FAILED, trackId)

    fun approveDelete() {
        deleteApproved = true
        val req = pendingRetry
        pendingRetry = null
        if (req != null) begin(req.kind, req.trackId)
    }

    private fun begin(kind: QueueStatus, trackId: String?) {
        val s = _state.value
        if (s.job != null || s.importing || s.lyrics.running) return
        val rows = s.queue.filter { it.status == kind && (trackId == null || it.id == trackId) }
        if (rows.isEmpty()) return
        if (s.settings.deleteSource && !deleteApproved) {
            pendingRetry = RetryRequest(kind, trackId)
            setSheet(SheetState.ConfirmDelete)
            return
        }
        startRun(kind, trackId)
    }

    private fun startRun(kind: QueueStatus, trackId: String?) {
        val s = _state.value
        val cfg = s.settings
        val outUri = cfg.outputUri
        if (outUri == null) {
            openOutputChooser(OutputTarget.SAVED, "请先选择输出目录，转换结果会保存到这里。")
            return
        }
        val rows = s.queue.filter { it.status == kind && (trackId == null || it.id == trackId) }
        if (rows.isEmpty()) return
        val rowIds = rows.map { it.id }
        val job = JobState(config = cfg, rowIds = rowIds)
        _state.update {
            it.copy(
                job = job,
                sheet = null,
                toast = null,
                managing = false,
                selected = emptySet(),
            )
        }
        val active = rowIds.toSet()
        val request = ConversionRequest(
            tracks = rows.map { it.track },
            outputTreeUri = Uri.parse(outUri),
            options = cfg.toBackendOptions(),
            reservedOutputs = s.queue.mapNotNull { if (it.outputTreeUri == outUri) it.outputPath else null }.toSet(),
            retainedSources = s.queue.filter { it.id !in active && it.status != QueueStatus.OK }.map { it.track },
        )
        convertJob = viewModelScope.launch {
            var finishedNormally = false
            var failure: Throwable? = null
            try {
                backend.convert(request, stopRequested = { _state.value.job?.stopping == true }).collect { event ->
                    if (event is ConversionEvent.Completed) finishedNormally = !event.summary.cancelled
                    handleConversionEvent(event)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            } finally {
                finishRun(cancelled = !finishedNormally, error = failure)
            }
        }
    }

    private fun handleConversionEvent(event: ConversionEvent) {
        when (event) {
            is ConversionEvent.Started -> Unit
            is ConversionEvent.TrackStarted -> {
                val id = event.track.id
                _state.update { st ->
                    if (st.job == null) return@update st
                    st.copy(
                        queue = st.queue.map { item ->
                            if (item.id == id) item.copy(status = QueueStatus.RUNNING, reason = "") else item
                        },
                    )
                }
            }
            is ConversionEvent.TrackFinished -> {
                val r = event.result
                val mapped = r.status.toQueueStatus()
                // Results are mapped back to the original queue position by track.id.
                val id = r.track.id
                _state.update { st ->
                    val job = st.job ?: return@update st
                    val cfg = job.config
                    val exists = st.queue.any { it.id == id }
                    val queue = if (exists) {
                        st.queue.map { item ->
                            if (item.id != id) item
                            else item.copy(
                                status = mapped,
                                reason = r.reason,
                                outputPath = r.outputRelativePath,
                                outputTreeUri = cfg.outputUri,
                                outputUri = r.outputUri?.toString(),
                                outputLabel = if (r.outputRelativePath != null) cfg.outputLabel.ifBlank { "已选择文件夹" } else item.outputLabel,
                                attempts = item.attempts + 1,
                            )
                        }
                    } else {
                        st.queue
                    }
                    st.copy(queue = queue, job = job.copy(done = (job.done + 1).coerceAtMost(job.rowIds.size)))
                }
            }
            is ConversionEvent.Completed -> Unit
        }
    }

    private fun TrackStatus.toQueueStatus(): QueueStatus = when (this) {
        TrackStatus.OK -> QueueStatus.OK
        TrackStatus.PARTIAL -> QueueStatus.PARTIAL
        TrackStatus.SKIPPED -> QueueStatus.SKIPPED
        TrackStatus.FAILED -> QueueStatus.FAILED
    }

    fun stopConversion() {
        val job = _state.value.job ?: return
        if (job.stopping) return
        // Keep collecting: a SAF write already in progress must still reach queue and history.
        _state.update { it.copy(job = it.job?.copy(stopping = true)) }
    }

    private fun finishRun(cancelled: Boolean, error: Throwable?) {
        val st = _state.value
        val job = st.job ?: return
        val cfg = job.config
        val doneCount = job.done.coerceIn(0, job.rowIds.size)
        val processedIds = job.rowIds.take(doneCount)

        // Cancelled runs: the row that was running goes back to "待转" (it was not committed).
        val queue = if (cancelled) {
            st.queue.map { q -> if (q.status == QueueStatus.RUNNING) q.copy(status = QueueStatus.PENDING, reason = "") else q }
        } else {
            st.queue
        }
        val processed = processedIds.mapNotNull { id -> queue.firstOrNull { it.id == id } }
        val ok = processed.count { it.status == QueueStatus.OK }
        val partial = processed.count { it.status == QueueStatus.PARTIAL }
        val skipped = processed.count { it.status == QueueStatus.SKIPPED }
        val failed = processed.count { it.status == QueueStatus.FAILED }
        val summaryText = buildSummary(ok, partial, skipped, failed)
        val now = System.currentTimeMillis()
        val firstItem = st.queue.firstOrNull { it.id == job.rowIds.firstOrNull() }
        val cover = runCatching { CoverUtil.thumbnailBase64(firstItem?.coverBytes) }.getOrNull()
        val record = HistoryRecord(
            id = now,
            timestamp = now,
            processed = doneCount,
            stopped = cancelled,
            ok = ok,
            partial = partial,
            skipped = skipped,
            failed = failed,
            outputUri = cfg.outputUri,
            outputLabel = cfg.outputLabel,
            coverBase64 = cover,
            lyrics = lyricsModeLabel(cfg),
        )
        val history = (listOf(record) + st.history).take(MAX_HISTORY)
        prefs.saveHistory(history)

        val failedRemaining = queue.count { it.status == QueueStatus.FAILED }
        val issues = processed
            .filter { it.status == QueueStatus.FAILED || it.status == QueueStatus.PARTIAL }
            .map {
                ResultIssue(
                    id = it.id,
                    title = it.displayTitle(),
                    reason = it.reason.ifBlank { if (it.status == QueueStatus.FAILED) "转换失败" else "部分内容写入失败" },
                )
            }
        val resultData = ResultData(
            hasErrors = issues.isNotEmpty(),
            summaryText = summaryText,
            processed = doneCount,
            total = job.total,
            issues = issues,
            outputUri = cfg.outputUri,
            outputLabel = cfg.outputLabel.ifBlank { "已选择文件夹" },
            lyricsMode = lyricsModeLabel(cfg),
            failedRemaining = failedRemaining,
        )
        val showResult = !cancelled && st.screen == AppScreen.HOME && st.sheet == null
        _state.update { cur ->
            cur.copy(
                queue = queue,
                job = null,
                history = history,
                sheet = if (showResult) SheetState.Result(resultData) else cur.sheet,
                toast = if (showResult) null else cur.toast,
            )
        }
        when {
            error != null -> showToast("转换中断：${friendlyError(error, "未知错误")}")
            cancelled -> showToast("已停止 $doneCount 首")
            !showResult -> showToast("已完成 $doneCount 首")
        }
    }

    // -----------------------------------------------------------------------------------------
    // Settings
    // -----------------------------------------------------------------------------------------

    fun updateDraftTemplate(value: String) {
        val limited = value.take(MAX_TEMPLATE_LENGTH)
        _state.update { if (it.screen != AppScreen.SETTINGS) it else it.copy(draft = it.draft.copy(template = limited)) }
    }

    fun setDraftConflict(index: Int) {
        val choice = ConflictChoice.entries.getOrNull(index) ?: return
        _state.update { it.copy(draft = it.draft.copy(conflict = choice)) }
    }

    fun setDraftLyricsMode(index: Int) {
        val mode = LyricsPlacement.entries.getOrNull(index) ?: return
        _state.update { st ->
            if (st.draft.wav) st else st.copy(draft = st.draft.copy(lyricsMode = mode))
        }
    }

    fun toggleDraftKeepTree() = _state.update { it.copy(draft = it.draft.copy(keepTree = !it.draft.keepTree)) }

    fun toggleDraftLyrics() = _state.update { it.copy(draft = it.draft.copy(lyrics = !it.draft.lyrics)) }

    fun toggleDraftWav() = _state.update { it.copy(draft = it.draft.copy(wav = !it.draft.wav)) }

    fun toggleDraftDeleteSource() = _state.update { it.copy(draft = it.draft.copy(deleteSource = !it.draft.deleteSource)) }

    fun restoreDefaults() {
        _state.update { st ->
            // Keep the output folder selection (persisted SAF grant) so the user does not have to
            // re-pick it; every other option returns to its default (overwrite / embed / no wav ...).
            val reset = AppSettings(outputUri = st.draft.outputUri, outputLabel = st.draft.outputLabel)
            st.copy(draft = reset, settingsResetTick = st.settingsResetTick + 1)
        }
        showToast("已恢复默认选项，保存后生效")
    }

    fun openTemplateChooser() {
        if (_state.value.screen != AppScreen.SETTINGS) return
        setSheet(SheetState.Templates)
    }

    fun selectTemplate(template: String) {
        _state.update { it.copy(draft = it.draft.copy(template = template), sheet = null) }
    }

    fun saveSettings() {
        val s = _state.value
        val template = s.draft.template.trim().ifEmpty { DEFAULT_TEMPLATE }
        val cleaned = s.draft.copy(template = template)
        if (!cleaned.deleteSource) deleteApproved = false
        prefs.saveSettings(cleaned)
        _state.update {
            it.copy(
                settings = cleaned,
                draft = cleaned,
                screen = AppScreen.HOME,
                sheet = null,
                toast = null,
            )
        }
        showToast(if (s.job != null) "设置将在下一批生效" else "设置已保存")
    }

    // -----------------------------------------------------------------------------------------
    // Output folders / output file listing
    // -----------------------------------------------------------------------------------------

    fun chooseOutputFolder(target: OutputTarget) {
        openOutputChooser(target, null)
    }

    private fun openOutputChooser(target: OutputTarget, notice: String?) {
        val st = _state.value
        val cur = if (target == OutputTarget.DRAFT) st.draft else st.settings
        val choices = outputChoices(st.recents, cur)
        val choice = choices.firstOrNull { it.uri == cur.outputUri }?.uri ?: choices.firstOrNull()?.uri
        setSheet(SheetState.OutputChooser(target = target, choiceUri = choice, notice = notice))
    }

    fun selectChooserChoice(uri: String) {
        _state.update { st ->
            val sheet = st.sheet
            if (sheet is SheetState.OutputChooser) st.copy(sheet = sheet.copy(choiceUri = uri)) else st
        }
    }

    /** Result of the system tree picker opened from the "选择输出目录" sheet. */
    fun onOutputTreePicked(uri: Uri, target: OutputTarget) {
        val label = runCatching { labelForTreeUri(uri) }.getOrDefault("已选择文件夹")
        val dir = OutputDir(uri.toString(), label)
        val recents = addRecent(_state.value.recents, dir)
        prefs.saveRecents(recents)
        _state.update { st ->
            val sheet = st.sheet
            st.copy(
                recents = recents,
                sheet = if (sheet is SheetState.OutputChooser) sheet.copy(target = target, choiceUri = dir.uri) else sheet,
            )
        }
    }

    fun useChooserFolder() {
        val st = _state.value
        val sheet = st.sheet as? SheetState.OutputChooser ?: return
        val uri = sheet.choiceUri ?: return
        val cur = if (sheet.target == OutputTarget.DRAFT) st.draft else st.settings
        val dirs = outputChoices(st.recents, cur)
        val label = dirs.firstOrNull { it.uri == uri }?.label
            ?: runCatching { labelForTreeUri(Uri.parse(uri)) }.getOrDefault("已选择文件夹")
        val recents = addRecent(st.recents, OutputDir(uri, label))
        prefs.saveRecents(recents)
        if (sheet.target == OutputTarget.DRAFT) {
            _state.update {
                it.copy(
                    recents = recents,
                    draft = it.draft.copy(outputUri = uri, outputLabel = label),
                    sheet = null,
                )
            }
        } else {
            val updated = _state.value.settings.copy(outputUri = uri, outputLabel = label)
            prefs.saveSettings(updated)
            _state.update {
                it.copy(
                    recents = recents,
                    settings = updated,
                    draft = if (it.draft.outputUri == updated.outputUri) it.draft.copy(outputLabel = label) else it.draft,
                    sheet = null,
                )
            }
        }
    }

    fun openDraftOutputFiles() {
        val d = _state.value.draft
        val uri = d.outputUri
        if (uri == null) {
            openOutputChooser(OutputTarget.DRAFT, "请先选择输出目录，再打开查看文件。")
            return
        }
        openOutputFiles(uri, d.outputLabel.ifBlank { runCatching { labelForTreeUri(Uri.parse(uri)) }.getOrDefault("输出目录") })
    }

    fun openSavedOutputFiles() {
        val s = _state.value.settings
        val uri = s.outputUri
        if (uri == null) {
            openOutputChooser(OutputTarget.SAVED, "请先选择输出目录，转换结果会保存到这里。")
            return
        }
        openOutputFiles(uri, s.outputLabel.ifBlank { runCatching { labelForTreeUri(Uri.parse(uri)) }.getOrDefault("输出目录") })
    }

    fun openResultOutputFiles() {
        val sheet = _state.value.sheet as? SheetState.Result ?: return
        openOutputFiles(sheet.data.outputUri, sheet.data.outputLabel)
    }

    fun openHistoryRecord(recordId: Long) {
        val record = _state.value.history.firstOrNull { it.id == recordId } ?: return
        val uri = record.outputUri
        if (uri == null) {
            showToast("这条记录没有输出目录信息")
            return
        }
        openOutputFiles(uri, record.outputLabel.ifBlank { runCatching { labelForTreeUri(Uri.parse(uri)) }.getOrDefault("输出目录") })
    }

    private fun openOutputFiles(uri: String?, label: String) {
        if (uri == null) {
            showToast("请先选择输出目录")
            return
        }
        val id = ++sheetSeq
        setSheet(SheetState.OutputFiles(id = id, uri = uri, label = label, loading = true))
        outputFilesJob?.cancel()
        outputFilesJob = viewModelScope.launch {
            try {
                // Hide system/thumbnail dotfiles (e.g. `.thumbnails/.database_uuid`) when the user
                // picks a broad folder such as `Music`; all regular files are kept.
                val files = backend.listOutputFiles(Uri.parse(uri))
                    .filterNot { path -> path.split('/').any { it.startsWith(".") } }
                _state.update { st ->
                    val sheet = st.sheet
                    if (sheet is SheetState.OutputFiles && sheet.id == id) {
                        st.copy(sheet = sheet.copy(loading = false, files = files, error = null))
                    } else {
                        st
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { st ->
                    val sheet = st.sheet
                    if (sheet is SheetState.OutputFiles && sheet.id == id) {
                        st.copy(sheet = sheet.copy(loading = false, error = friendlyError(e, "无法读取输出目录")))
                    } else {
                        st
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Standalone lyrics download (fixed public Music/LRC — implemented by the backend)
    // -----------------------------------------------------------------------------------------

    fun openDownloadLyrics() {
        setSheet(SheetState.DownloadLyrics)
    }

    /** Row tap in the download sheet: ask the UI to launch the system folder picker. */
    fun requestLyricsFolder() {
        if (_state.value.lyrics.running) return
        pendingLyricsAutoStart = false
        _state.update { it.copy(lyricsPickRequest = it.lyricsPickRequest + 1) }
    }

    /** Result of the system folder picker for the standalone lyrics destination. */
    fun onLyricsTreePicked(uri: Uri) {
        val label = runCatching { labelForTreeUri(uri) }.getOrDefault("已选择文件夹")
        val dir = OutputDir(uri.toString(), label)
        prefs.saveLyricsTree(dir)
        _state.update { it.copy(lyricsTreeUri = dir.uri, lyricsTreeLabel = dir.label) }
        if (pendingLyricsAutoStart) {
            pendingLyricsAutoStart = false
            startLyricsDownload()
        }
    }

    /** The user backed out of the lyrics folder picker. */
    fun onLyricsTreePickCancelled() {
        if (!pendingLyricsAutoStart) return
        pendingLyricsAutoStart = false
        _state.update { it.copy(lyrics = it.lyrics.copy(note = LYRICS_NEED_DIR)) }
    }

    fun setLyricsKind(kind: LyricsKind) {
        _state.update { st ->
            if (st.lyrics.running) st else st.copy(lyrics = st.lyrics.copy(kind = kind, note = ""))
        }
    }

    fun setLyricsInput(value: String) {
        val limited = value.take(MAX_LYRICS_INPUT)
        _state.update { st ->
            if (st.lyrics.running) st else st.copy(lyrics = st.lyrics.copy(input = limited))
        }
    }

    fun startLyricsDownload() {
        val s = _state.value
        if (s.job != null || s.lyrics.running) return
        if (s.lyrics.input.trim().isEmpty()) {
            _state.update { it.copy(lyrics = it.lyrics.copy(note = LYRICS_INVALID_INPUT)) }
            return
        }
        val treeUri = s.lyricsTreeUri
        if (treeUri == null) {
            // No destination yet: open the folder picker and start automatically once chosen.
            pendingLyricsAutoStart = true
            _state.update {
                it.copy(
                    lyrics = it.lyrics.copy(note = LYRICS_NEED_DIR),
                    lyricsPickRequest = it.lyricsPickRequest + 1,
                )
            }
            return
        }
        val kind = s.lyrics.kind
        _state.update {
            it.copy(
                lyrics = it.lyrics.copy(
                    running = true,
                    note = if (kind == LyricsKind.SONG) "正在查询歌曲…" else "正在查询歌单…",
                    done = 0,
                    total = 0,
                    saved = 0,
                    skipped = 0,
                    missing = 0,
                    failed = 0,
                ),
            )
        }
        val request = LyricsDownloadRequest(
            kind = when (kind) {
                LyricsKind.SONG -> LyricsTargetKind.SONG
                LyricsKind.PLAYLIST -> LyricsTargetKind.PLAYLIST
            },
            input = s.lyrics.input.trim(),
            destinationTreeUri = Uri.parse(treeUri),
        )
        lyricsJob = viewModelScope.launch {
            var terminal = false
            try {
                backend.downloadLyrics(request).collect { event ->
                    when (event) {
                        is LyricsDownloadEvent.Progress -> {
                            _state.update { st ->
                                val l = st.lyrics
                                st.copy(
                                    lyrics = l.copy(
                                        running = true,
                                        done = event.done,
                                        total = event.total,
                                        saved = event.saved,
                                        skipped = event.skipped,
                                        missing = event.missing,
                                        failed = event.failed,
                                        note = if (event.total > 0) "下载歌词 ${event.done} / ${event.total}" else l.note,
                                    ),
                                )
                            }
                        }
                        is LyricsDownloadEvent.Completed -> {
                            terminal = true
                            val sum = event.summary
                            _state.update { st ->
                                st.copy(
                                    lyrics = st.lyrics.copy(
                                        running = false,
                                        done = sum.total,
                                        total = sum.total,
                                        saved = sum.saved,
                                        skipped = sum.skipped,
                                        missing = sum.missing,
                                        failed = sum.failed,
                                        note = if (sum.cancelled) cancelledLyricsNote(sum.saved, sum.skipped, sum.missing)
                                        else "已完成：保存 ${sum.saved}，已有 ${sum.skipped}，无歌词 ${sum.missing}，失败 ${sum.failed}",
                                    ),
                                )
                            }
                        }
                        is LyricsDownloadEvent.Failed -> {
                            terminal = true
                            _state.update { st ->
                                st.copy(
                                    lyrics = st.lyrics.copy(
                                        running = false,
                                        note = event.reason.ifBlank { "下载失败，请重试" },
                                    ),
                                )
                            }
                        }
                    }
                }
                if (!terminal) {
                    _state.update { st ->
                        val l = st.lyrics
                        if (!l.running) st else st.copy(lyrics = l.copy(running = false, note = cancelledLyricsNote(l.saved, l.skipped, l.missing)))
                    }
                }
            } catch (e: CancellationException) {
                // User pressed "取消下载" or closed the sheet: report the last progress counters.
                _state.update { st ->
                    val l = st.lyrics
                    if (!l.running) st else st.copy(lyrics = l.copy(running = false, note = cancelledLyricsNote(l.saved, l.skipped, l.missing)))
                }
            } catch (e: Exception) {
                _state.update { st ->
                    st.copy(lyrics = st.lyrics.copy(running = false, note = friendlyError(e, "下载失败，请重试")))
                }
            }
        }
    }

    fun cancelLyricsDownload() {
        if (!_state.value.lyrics.running) return
        lyricsJob?.cancel()
    }

    private fun cancelledLyricsNote(saved: Int, skipped: Int, missing: Int): String =
        "已取消：保存 $saved，已有 $skipped，无歌词 $missing"

    private fun friendlyError(e: Throwable, fallback: String): String {
        val msg = e.message?.trim().orEmpty()
        return msg.ifEmpty { fallback }
    }
}
