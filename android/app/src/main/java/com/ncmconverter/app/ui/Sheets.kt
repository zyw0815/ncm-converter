package com.ncmconverter.app.ui

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ncmconverter.app.AppViewModel
import com.ncmconverter.app.CoverUtil
import com.ncmconverter.app.LYRICS_WAIT_CONVERSION
import com.ncmconverter.app.LyricsKind
import com.ncmconverter.app.MAX_LYRICS_INPUT
import com.ncmconverter.app.OutputTarget
import com.ncmconverter.app.PLACEHOLDER_ITEM
import com.ncmconverter.app.QueueItem
import com.ncmconverter.app.QueueStatus
import com.ncmconverter.app.R
import com.ncmconverter.app.ResultData
import com.ncmconverter.app.SheetState
import com.ncmconverter.app.UiState
import com.ncmconverter.app.displayTitle
import com.ncmconverter.app.labelForTreeUri
import com.ncmconverter.app.lyricsDestinationLabel
import com.ncmconverter.app.outputChoices
import com.ncmconverter.app.outputName
import com.ncmconverter.app.sizeLabel
import com.ncmconverter.app.stateDescription

/** Scrim + bottom sheet host with the prototype's rise/fade animation and scroll retention rules. */
@Composable
fun SheetHost(
    state: UiState,
    vm: AppViewModel,
    onPickOutputTree: (OutputTarget, String?) -> Unit,
    onPickLyricsTree: () -> Unit,
) {
    val sheet = state.sheet
    var lastSheet by remember { mutableStateOf<SheetState?>(null) }
    val current = sheet ?: lastSheet
    if (sheet != null && lastSheet != sheet) lastSheet = sheet
    val visible = sheet != null
    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.matchParentSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LocalAppColors.current.scrim)
                    .tap { vm.closeSheet() },
            )
        }
        AnimatedVisibility(
            visible = visible,
            enter = slideInVertically(animationSpec = tween(220, easing = FastOutSlowInEasing)) { full -> full / 5 } + fadeIn(tween(180)),
            exit = slideOutVertically(animationSpec = tween(170)) { full -> full / 6 } + fadeOut(tween(140)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            current?.let { SheetContainer(it, state, vm, onPickOutputTree, onPickLyricsTree) }
        }
    }
}

private fun SheetState.key(): String = when (this) {
    is SheetState.RowMenu -> "menu:$trackId"
    is SheetState.Info -> "info:$trackId"
    SheetState.ConfirmClear -> "clear"
    SheetState.ConfirmDelete -> "delete"
    SheetState.Templates -> "templates"
    is SheetState.OutputChooser -> "chooser:${target.name}:${notice.orEmpty()}"
    is SheetState.OutputFiles -> "files:$id"
    SheetState.DownloadLyrics -> "download"
    is SheetState.Result -> "result:${data.processed}:${data.total}:${data.summaryText}:${data.issues.size}"
}

@Composable
private fun sheetTitle(sheet: SheetState, state: UiState): String = when (sheet) {
    is SheetState.RowMenu -> state.queue.firstOrNull { it.id == sheet.trackId }?.displayTitle() ?: "歌曲"
    is SheetState.Info -> "歌曲信息"
    SheetState.ConfirmClear -> "清空队列？"
    SheetState.ConfirmDelete -> "确认删除原文件？"
    SheetState.Templates -> "文件命名"
    is SheetState.OutputChooser -> "选择输出目录"
    is SheetState.OutputFiles -> "输出目录"
    SheetState.DownloadLyrics -> "下载歌词"
    is SheetState.Result -> if (sheet.data.hasErrors) "转换结束" else "转换完成"
}

@Composable
private fun SheetContainer(
    sheet: SheetState,
    state: UiState,
    vm: AppViewModel,
    onPickOutputTree: (OutputTarget, String?) -> Unit,
    onPickLyricsTree: () -> Unit,
) {
    val c = LocalAppColors.current
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val scrollState = remember(sheet.key()) { androidx.compose.foundation.ScrollState(0) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = screenHeight * 0.92f)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
            .background(c.bg)
            // Swallow taps on blank sheet areas so they never reach the scrim behind the sheet.
            .pointerInput(Unit) { detectTapGestures { } }
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 10.dp),
    ) {
        // Drag handle
        Box(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(modifier = Modifier.size(38.dp, 4.dp).clip(RoundedCornerShape(5.dp)).background(c.line))
        }
        // Title + close
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Txt(
                text = sheetTitle(sheet, state),
                modifier = Modifier.weight(1f),
                color = c.fg,
                size = 20.sp,
                weight = FontWeight.W700,
                letterSpacing = (-0.35).sp,
                maxLines = 1,
            )
            Box(
                modifier = Modifier
                    .offset(x = 11.dp)
                    .size(46.dp, 48.dp)
                    .pressable { vm.closeSheet() }
                    .semantics {
                        role = Role.Button
                        contentDescription = "关闭"
                    },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(id = R.drawable.ic_close, tint = c.muted, size = 21.dp)
            }
        }
        // Scrollable content
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(bottom = 1.dp),
        ) {
            SheetBody(sheet, state, vm, onPickOutputTree, onPickLyricsTree)
        }
        SheetActions(sheet, state, vm)
    }
}

@Composable
private fun SheetBody(
    sheet: SheetState,
    state: UiState,
    vm: AppViewModel,
    onPickOutputTree: (OutputTarget, String?) -> Unit,
    onPickLyricsTree: () -> Unit,
) {
    when (sheet) {
        is SheetState.RowMenu -> RowMenuBody(sheet, state, vm)
        is SheetState.Info -> InfoBody(sheet, state)
        SheetState.ConfirmClear -> ConfirmClearBody(state)
        SheetState.ConfirmDelete -> ConfirmDeleteBody()
        SheetState.Templates -> TemplatesBody(state, vm)
        is SheetState.OutputChooser -> OutputChooserBody(sheet, state, vm, onPickOutputTree)
        is SheetState.OutputFiles -> OutputFilesBody(sheet)
        SheetState.DownloadLyrics -> DownloadLyricsBody(state, vm, onPickLyricsTree)
        is SheetState.Result -> ResultBody(sheet.data, vm)
    }
}

// -------------------------------------------------------------------------------------------------
// Shared sheet pieces
// -------------------------------------------------------------------------------------------------

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier, color: Color = LocalAppColors.current.muted) {
    Txt(
        text = text,
        modifier = modifier.padding(bottom = 6.dp),
        color = color,
        size = 13.sp,
        lineHeight = 20.sp,
    )
}

@Composable
private fun SheetRowTopBorder(index: Int, color: Color): Modifier =
    if (index > 0) {
        Modifier.drawBehind {
            drawLine(color, Offset(0f, 0.5.dp.toPx()), Offset(size.width, 0.5.dp.toPx()), 1.dp.toPx())
        }
    } else {
        Modifier
    }

@Composable
private fun MenuRow(
    icon: Int,
    text: String,
    onClick: () -> Unit,
    danger: Boolean = false,
    index: Int = 0,
) {
    val c = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 55.dp)
            .then(SheetRowTopBorder(index, c.line))
            .pressable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        AppIcon(id = icon, tint = if (danger) c.danger else c.muted, size = 21.dp)
        Txt(text = text, color = c.fg, size = 15.sp, weight = FontWeight.W500, maxLines = 1)
    }
}

@Composable
private fun PairRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

// -------------------------------------------------------------------------------------------------
// Row menu
// -------------------------------------------------------------------------------------------------

@Composable
private fun RowMenuBody(sheet: SheetState.RowMenu, state: UiState, vm: AppViewModel) {
    val item = state.queue.firstOrNull { it.id == sheet.trackId } ?: return
    Column(modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
        MenuRow(
            icon = R.drawable.ic_info,
            text = "歌曲信息",
            index = 0,
            onClick = { vm.openInfo(sheet.trackId) },
        )
        if (item.status == QueueStatus.FAILED) {
            MenuRow(
                icon = R.drawable.ic_retry,
                text = "重试此曲",
                index = 1,
                onClick = { vm.retryTrack(sheet.trackId) },
            )
        }
        MenuRow(
            icon = R.drawable.ic_remove,
            text = "从队列移除",
            danger = true,
            index = if (item.status == QueueStatus.FAILED) 2 else 1,
            onClick = { vm.removeTrack(sheet.trackId) },
        )
    }
}

// -------------------------------------------------------------------------------------------------
// Song info
// -------------------------------------------------------------------------------------------------

@Composable
private fun InfoBody(sheet: SheetState.Info, state: UiState) {
    val c = LocalAppColors.current
    val item = state.queue.firstOrNull { it.id == sheet.trackId }
    if (item == null) {
        Txt(
            text = "这首歌已不在队列中",
            color = c.muted,
            size = 13.sp,
            modifier = Modifier.padding(vertical = 20.dp),
        )
        return
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 15.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            CoverBox(
                bitmap = CoverUtil.rememberCover(item.coverBytes, maxEdge = 256),
                size = 114.dp,
                radius = 18.dp,
                modifier = Modifier.shadow(
                    elevation = 12.dp,
                    shape = RoundedCornerShape(18.dp),
                    clip = false,
                    ambientColor = Color(0x22061D51),
                    spotColor = Color(0x44061D51),
                ),
            )
            Spacer(Modifier.height(17.dp))
            Txt(
                text = item.displayTitle(),
                color = c.fg,
                size = 21.sp,
                weight = FontWeight.W700,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            Spacer(Modifier.height(5.dp))
            Txt(
                text = item.artist.ifBlank { "未知歌手" },
                color = c.muted,
                size = 14.sp,
                textAlign = TextAlign.Center,
                lineHeight = 20.sp,
            )
        }
        MetaRow(label = "专辑", value = item.album.ifBlank { "未知专辑" })
        MetaRow(label = "文件格式", value = item.sourceKind)
        MetaRow(label = "大小", value = sizeLabel(item.sizeBytes))
        MetaRow(label = "文件名", value = item.displayName)
        MetaRow(label = "状态", value = stateDescription(item, state.settings))
        val output = when {
            item.outputPath != null -> "${item.outputLabel ?: state.settings.outputLabel.ifBlank { "已选择文件夹" }} / ${item.outputPath}"
            item.status == QueueStatus.PENDING -> outputName(item, state.settings)
            else -> null
        }
        if (output != null) {
            MetaRow(label = if (item.outputPath != null) "输出文件" else "输出预览", value = output)
        }
        Spacer(Modifier.height(4.dp))
    }
}

// -------------------------------------------------------------------------------------------------
// Confirmations
// -------------------------------------------------------------------------------------------------

@Composable
private fun ConfirmClearBody(state: UiState) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Hint("从队列移除全部 ${state.queue.size} 首歌曲，保留原文件和转换记录。")
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun ConfirmDeleteBody() {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Hint("仅在转换成功后删除原文件，删除后无法恢复。共用的同名 LRC 会等相关歌曲全部成功后再删除。")
        Spacer(Modifier.height(4.dp))
    }
}

// -------------------------------------------------------------------------------------------------
// Template chooser
// -------------------------------------------------------------------------------------------------

@Composable
private fun TemplatesBody(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val draft = state.draft
    val sample = state.queue.firstOrNull() ?: PLACEHOLDER_ITEM
    Column(modifier = Modifier.fillMaxWidth()) {
        Hint("选择模板，也可以在命名框里自定义。用 / 建立子文件夹。")
        com.ncmconverter.app.TEMPLATE_PRESETS.forEachIndexed { index, template ->
            val selected = draft.template == template
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 65.dp)
                    .then(SheetRowTopBorder(index, c.line))
                    .pressable { vm.selectTemplate(template) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Txt(text = template, color = c.fg, size = 15.sp, weight = FontWeight.W500, maxLines = 1)
                    Txt(
                        text = outputName(sample, draft.copy(template = template)),
                        color = c.muted,
                        size = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                Ring(checked = selected)
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

// -------------------------------------------------------------------------------------------------
// Output folder chooser
// -------------------------------------------------------------------------------------------------

@Composable
private fun OutputChooserBody(
    sheet: SheetState.OutputChooser,
    state: UiState,
    vm: AppViewModel,
    onPickOutputTree: (OutputTarget, String?) -> Unit,
) {
    val c = LocalAppColors.current
    val cur = if (sheet.target == OutputTarget.DRAFT) state.draft else state.settings
    val choices = outputChoices(state.recents, cur)
    Column(modifier = Modifier.fillMaxWidth()) {
        Hint(sheet.notice ?: "选择音乐文件的保存位置。")
        choices.forEachIndexed { index, dir ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 55.dp)
                    .then(SheetRowTopBorder(index, c.line))
                    .pressable { vm.selectChooserChoice(dir.uri) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                AppIcon(id = R.drawable.ic_folder, tint = c.muted, size = 21.dp)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Txt(text = dir.label, color = c.fg, size = 15.sp, weight = FontWeight.W500, maxLines = 1)
                }
                Ring(checked = sheet.choiceUri == dir.uri)
            }
        }
        val otherIndex = choices.size
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 55.dp)
                .then(SheetRowTopBorder(otherIndex, c.line))
                .pressable { onPickOutputTree(sheet.target, sheet.choiceUri ?: cur.outputUri) }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            AppIcon(id = R.drawable.ic_folder, tint = c.muted, size = 21.dp)
            Txt(
                text = "选择其他文件夹…",
                modifier = Modifier.weight(1f),
                color = c.fg,
                size = 15.sp,
                weight = FontWeight.W500,
                maxLines = 1,
            )
            AppIcon(id = R.drawable.ic_next, tint = c.muted, size = 20.dp)
        }
        Spacer(Modifier.height(4.dp))
    }
}

// -------------------------------------------------------------------------------------------------
// Output folder file list
// -------------------------------------------------------------------------------------------------

@Composable
private fun OutputFilesBody(sheet: SheetState.OutputFiles) {
    val c = LocalAppColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
        val error = sheet.error
        when {
            sheet.loading -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SpinningIcon(id = R.drawable.ic_spin, tint = c.primary, size = 16.dp)
                    Txt(text = "正在读取目录…", color = c.muted, size = 13.sp)
                }
            }
            error != null -> {
                Hint(error, color = c.danger)
                Hint("可能输出目录的访问授权已失效，请在设置中重新选择输出目录。")
                Spacer(Modifier.height(6.dp))
            }
            else -> {
                Hint("${sheet.label} · ${sheet.files.size} 个文件")
                if (sheet.files.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(140.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Txt(text = "此文件夹为空", color = c.muted, size = 13.sp)
                    }
                } else {
                    sheet.files.forEachIndexed { index, path ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .then(SheetRowTopBorder(index, c.line))
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                                            val isLrc = path.endsWith(".lrc", ignoreCase = true)
                            AppIcon(
                                id = if (isLrc) R.drawable.ic_file else R.drawable.ic_music,
                                tint = c.primary,
                                size = 20.dp,
                            )
                            Txt(
                                text = path,
                                modifier = Modifier.weight(1f),
                                color = c.fg,
                                size = 14.sp,
                                weight = FontWeight.W400,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

// -------------------------------------------------------------------------------------------------
// Download lyrics
// -------------------------------------------------------------------------------------------------

@Composable
private fun DownloadLyricsBody(state: UiState, vm: AppViewModel, onPickLyricsTree: () -> Unit) {
    val c = LocalAppColors.current
    val task = state.lyrics
    val running = task.running
    val blocked = state.job != null
    val note = if (blocked && !running) LYRICS_WAIT_CONVERSION else task.note
    val treeUri = state.lyricsTreeUri
    val dirChosen = !treeUri.isNullOrBlank()
    val dirLabel = if (dirChosen) {
        val raw = state.lyricsTreeLabel.ifBlank { runCatching { labelForTreeUri(Uri.parse(treeUri)) }.getOrDefault("已选择文件夹") }
        lyricsDestinationLabel(raw)
    } else {
        "未选择，点击选择 Music 文件夹"
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Segmented(
            options = LyricsKind.entries.map { it.label },
            active = task.kind.ordinal,
            enabled = !running,
            onSelect = { index -> LyricsKind.entries.getOrNull(index)?.let(vm::setLyricsKind) },
        )
        Spacer(Modifier.height(12.dp))
        Txt(
            text = "${task.kind.label} ID 或网易云分享网址",
            modifier = Modifier.padding(top = 1.dp, bottom = 9.dp),
            color = c.fg,
            size = 14.sp,
            weight = FontWeight.W600,
            maxLines = 1,
        )
        AppTextField(
            value = task.input,
            onValueChange = vm::setLyricsInput,
            placeholder = "输入 ID 或粘贴链接",
            height = 47.dp,
            maxLength = MAX_LYRICS_INPUT,
            imeAction = ImeAction.Done,
            onImeAction = { vm.startLyricsDownload() },
            enabled = !running,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .pressable(enabled = !running, onClick = onPickLyricsTree)
                .semantics {
                    role = Role.Button
                    contentDescription = "选择歌词下载目录，当前：$dirLabel"
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Txt(text = "独立下载目录", color = c.muted, size = 14.sp, maxLines = 1)
            Spacer(Modifier.width(10.dp))
            Txt(
                text = dirLabel,
                modifier = Modifier.weight(1f),
                color = if (dirChosen) c.fg else c.primary,
                size = 14.sp,
                weight = FontWeight.W500,
                textAlign = TextAlign.End,
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
            AppIcon(id = R.drawable.ic_down, tint = c.primary, size = 16.dp)
        }
        Hint("LRC 会保存到所选目录下的 LRC 文件夹，已有文件会跳过。此目录独立于音频输出目录。")
        if (running) {
            val fraction = if (task.total > 0) task.done.toFloat() / task.total else 0f
            Spacer(Modifier.height(2.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(c.low),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(c.bright),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
        Txt(
            text = note,
            modifier = Modifier.padding(bottom = 6.dp),
            color = c.primary,
            size = 13.sp,
            lineHeight = 20.sp,
        )
    }
}

// -------------------------------------------------------------------------------------------------
// Result
// -------------------------------------------------------------------------------------------------

@Composable
private fun ResultBody(data: ResultData, vm: AppViewModel) {
    val c = LocalAppColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            AppIcon(
                id = if (data.hasErrors) R.drawable.ic_info_thin else R.drawable.ic_ok_thin,
                tint = if (data.hasErrors) c.warning else c.ok,
                size = 49.dp,
            )
            Spacer(Modifier.height(6.dp))
            Txt(
                text = data.summaryText.ifBlank { "已处理 ${data.processed} 首" },
                color = c.fg,
                size = 17.sp,
                weight = FontWeight.W600,
                textAlign = TextAlign.Center,
            )
            Txt(
                text = "本次处理 ${data.processed} / ${data.total} 首",
                color = c.muted,
                size = 13.sp,
                textAlign = TextAlign.Center,
            )
        }
        data.issues.forEach { issue ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.low)
                    .padding(horizontal = 13.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Txt(text = issue.title, color = c.fg, size = 14.sp, weight = FontWeight.W600, maxLines = 1)
                Txt(text = issue.reason, color = c.muted, size = 12.sp, lineHeight = 17.sp)
            }
        }
        MetaRow(label = "输出目录", value = data.outputLabel)
        MetaRow(label = "歌词", value = data.lyricsMode)
        Spacer(Modifier.height(4.dp))
        LinkButton(
            text = "查看输出文件",
            onClick = vm::openResultOutputFiles,
            icon = R.drawable.ic_open,
            iconSize = 16.dp,
            iconAtEnd = true,
            size = 13.sp,
            minHeight = 44.dp,
            contentPadding = PaddingValues(0.dp),
        )
    }
}

// -------------------------------------------------------------------------------------------------
// Bottom action area (outside the scroll region, like the prototype)
// -------------------------------------------------------------------------------------------------

@Composable
private fun SheetActions(sheet: SheetState, state: UiState, vm: AppViewModel) {
    when (sheet) {
        is SheetState.RowMenu, is SheetState.Templates, is SheetState.OutputFiles -> Unit

        SheetState.ConfirmClear -> Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            PairRow {
                AppButton(
                    text = "取消",
                    modifier = Modifier.weight(1f),
                    kind = AppButtonKind.SECONDARY,
                    height = 50.dp,
                    fontSize = 15.sp,
                    onClick = vm::closeSheet,
                )
                AppButton(
                    text = "确认清空",
                    modifier = Modifier.weight(1f),
                    kind = AppButtonKind.DESTRUCTIVE,
                    height = 50.dp,
                    fontSize = 15.sp,
                    onClick = vm::confirmClear,
                )
            }
        }

        SheetState.ConfirmDelete -> Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            PairRow {
                AppButton(
                    text = "取消",
                    modifier = Modifier.weight(1f),
                    kind = AppButtonKind.SECONDARY,
                    height = 50.dp,
                    fontSize = 15.sp,
                    onClick = vm::closeSheet,
                )
                AppButton(
                    text = "确认并转换",
                    modifier = Modifier.weight(1f),
                    kind = AppButtonKind.DESTRUCTIVE,
                    height = 50.dp,
                    fontSize = 15.sp,
                    onClick = vm::approveDelete,
                )
            }
        }

        is SheetState.Info -> {
            val item = state.queue.firstOrNull { it.id == sheet.trackId }
            if (state.job == null && item != null) {
                Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    if (item.status == QueueStatus.FAILED) {
                        AppButton(
                            text = "重试此曲",
                            kind = AppButtonKind.PRIMARY,
                            icon = R.drawable.ic_retry_bold,
                            onClick = { vm.retryTrack(item.id) },
                        )
                    } else {
                        AppButton(
                            text = "从队列移除",
                            kind = AppButtonKind.DESTRUCTIVE,
                            icon = R.drawable.ic_remove,
                            onClick = { vm.removeTrack(item.id) },
                        )
                    }
                }
            }
        }

        is SheetState.OutputChooser -> Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            AppButton(
                text = "使用此文件夹",
                enabled = sheet.choiceUri != null,
                onClick = vm::useChooserFolder,
            )
        }

        SheetState.DownloadLyrics -> Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            if (state.lyrics.running) {
                AppButton(
                    text = "取消下载",
                    kind = AppButtonKind.SECONDARY,
                    onClick = vm::cancelLyricsDownload,
                )
            } else {
                AppButton(
                    text = "下载 LRC",
                    enabled = state.job == null,
                    onClick = vm::startLyricsDownload,
                )
            }
        }

        is SheetState.Result -> Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            if (sheet.data.failedRemaining > 0) {
                PairRow {
                    AppButton(
                        text = "查看队列",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.SECONDARY,
                        height = 50.dp,
                        fontSize = 15.sp,
                        onClick = vm::closeSheet,
                    )
                    AppButton(
                        text = "重试失败 (${sheet.data.failedRemaining})",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.PRIMARY,
                        height = 50.dp,
                        fontSize = 15.sp,
                        onClick = vm::retryFailed,
                    )
                }
            } else {
                AppButton(
                    text = "查看队列",
                    onClick = vm::closeSheet,
                )
            }
        }
    }
}
