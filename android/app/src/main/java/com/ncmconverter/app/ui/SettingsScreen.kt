package com.ncmconverter.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ncmconverter.app.AppViewModel
import com.ncmconverter.app.ConflictChoice
import com.ncmconverter.app.DEFAULT_TEMPLATE
import com.ncmconverter.app.MAX_TEMPLATE_LENGTH
import com.ncmconverter.app.OutputTarget
import com.ncmconverter.app.PLACEHOLDER_ITEM
import com.ncmconverter.app.R
import com.ncmconverter.app.UiState
import com.ncmconverter.app.outputName

/** Shared page header: back chevron, 20sp title, optional primary action ("恢复默认设置"). */
@Composable
fun PageHead(
    title: String,
    onBack: () -> Unit,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val c = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 65.dp)
            .drawBehind {
                drawLine(
                    color = c.line,
                    start = Offset(0f, size.height - 0.5.dp.toPx()),
                    end = Offset(size.width, size.height - 0.5.dp.toPx()),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(start = 6.dp, end = 20.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(46.dp, 48.dp)
                .pressable(onClick = onBack)
                .semantics {
                    role = Role.Button
                    contentDescription = "返回首页"
                },
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(id = R.drawable.ic_back, tint = c.fg, size = 22.dp)
        }
        Spacer(Modifier.width(6.dp))
        Txt(
            text = title,
            modifier = Modifier.weight(1f),
            color = c.fg,
            size = 20.sp,
            weight = FontWeight.W700,
            letterSpacing = (-0.4).sp,
            maxLines = 1,
        )
        if (actionText != null && onAction != null) {
            LinkButton(
                text = actionText,
                onClick = onAction,
                size = 14.sp,
                weight = FontWeight.W500,
                minHeight = 48.dp,
                contentPadding = PaddingValues(horizontal = 5.dp),
            )
        }
    }
}

@Composable
fun SettingsScreen(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val scroll = rememberScrollState()
    LaunchedEffect(state.settingsResetTick) {
        if (state.settingsResetTick > 0) scroll.scrollTo(0)
    }
    val draft = state.draft
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        PageHead(
            title = "转换设置",
            onBack = vm::goHome,
            actionText = "恢复默认设置",
            onAction = vm::restoreDefaults,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(horizontal = 21.dp),
        ) {
            // ---- Output folder + naming template -------------------------------------------------
            Column(modifier = Modifier.padding(top = 4.dp, bottom = 11.dp)) {
                DirectoryRow(state, vm)
                FieldTitleRow(title = "文件命名", action = "选择模板", onAction = vm::openTemplateChooser)
                AppTextField(
                    value = draft.template,
                    onValueChange = vm::updateDraftTemplate,
                    placeholder = DEFAULT_TEMPLATE,
                    height = 45.dp,
                    maxLength = MAX_TEMPLATE_LENGTH,
                )
                Spacer(Modifier.height(7.dp))
                Txt(
                    text = "示例：${exampleName(state)}",
                    color = c.muted,
                    size = 12.sp,
                    lineHeight = 17.sp,
                )
            }
            LineDivider()

            // ---- Conflict policy ----------------------------------------------------------------
            Column(modifier = Modifier.padding(vertical = 16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Txt(text = "遇到同名文件", color = c.fg, size = 15.sp, weight = FontWeight.W600, maxLines = 1)
                    Spacer(Modifier.width(8.dp))
                    Txt(
                        text = draft.conflict.note,
                        modifier = Modifier.weight(1f),
                        color = c.muted,
                        size = 12.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Segmented(
                    options = ConflictChoice.entries.map { it.label },
                    active = draft.conflict.ordinal,
                    onSelect = vm::setDraftConflict,
                )
            }
            LineDivider()

            // ---- Switches ----------------------------------------------------------------------
            Column {
                SwitchRow(
                    title = "保留目录结构",
                    subtitle = "按导入文件夹的层级保存",
                    checked = draft.keepTree,
                    topBorder = false,
                    onToggle = vm::toggleDraftKeepTree,
                )
                SwitchRow(
                    title = "添加歌词",
                    subtitle = "优先使用同名 LRC，缺失时尝试在线匹配",
                    checked = draft.lyrics,
                    topBorder = true,
                    onToggle = vm::toggleDraftLyrics,
                )
                if (draft.lyrics) {
                    Segmented(
                        options = listOf("内嵌歌词", "外嵌 LRC"),
                        active = if (draft.wav) 1 else draft.lyricsMode.ordinal,
                        enabled = !draft.wav,
                        onSelect = vm::setDraftLyricsMode,
                        modifier = Modifier.semantics {
                            contentDescription = "歌词写入方式"
                        },
                    )
                }
                SwitchRow(
                    title = "转 WAV",
                    subtitle = if (draft.wav && draft.lyrics) "WAV 不支持内嵌，自动改为外嵌 LRC" else "将输出音频转为 WAV 格式",
                    checked = draft.wav,
                    // The mode segment sits between "添加歌词" and "转 WAV" only while lyrics are on;
                    // when it is hidden these two rows become adjacent, so the divider reappears.
                    topBorder = !draft.lyrics,
                    onToggle = vm::toggleDraftWav,
                )
                SwitchRow(
                    title = "删除原文件",
                    subtitle = "成功后删除源音频和同名 LRC，首次需确认",
                    checked = draft.deleteSource,
                    topBorder = true,
                    onToggle = vm::toggleDraftDeleteSource,
                )
            }
            LineDivider()

            // ---- Tools -------------------------------------------------------------------------
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .pressable(onClick = vm::openDownloadLyrics)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ToolIcon(icon = R.drawable.ic_download)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt(text = "下载歌词", color = c.fg, size = 15.sp, weight = FontWeight.W600, maxLines = 1)
                    Txt(text = "单独下载歌曲或公开歌单的 LRC", color = c.muted, size = 12.sp, maxLines = 2)
                }
                AppIcon(id = R.drawable.ic_next, tint = c.muted, size = 20.dp)
            }
            Spacer(Modifier.height(12.dp))
        }

        // ---- Fixed save bar --------------------------------------------------------------------
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.bg)
                .drawBehind {
                    drawLine(
                        color = c.line,
                        start = Offset(0f, 0.5.dp.toPx()),
                        end = Offset(size.width, 0.5.dp.toPx()),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
                .navigationBarsPadding(),
        ) {
            Box(modifier = Modifier.padding(start = 19.dp, end = 19.dp, top = 13.dp, bottom = 8.dp)) {
                AppButton(text = "保存设置", onClick = vm::saveSettings)
            }
        }
    }
}

private fun exampleName(state: UiState): String {
    val item = state.queue.firstOrNull() ?: PLACEHOLDER_ITEM
    return outputName(item, state.draft)
}

@Composable
private fun DirectoryRow(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val draft = state.draft
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .drawBehind {
                drawLine(
                    color = c.line,
                    start = Offset(0f, size.height - 0.5.dp.toPx()),
                    end = Offset(size.width, size.height - 0.5.dp.toPx()),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .pressable { vm.chooseOutputFolder(OutputTarget.DRAFT) }
                .semantics {
                    role = Role.Button
                    contentDescription = "更改输出目录：${draft.outputLabel.ifBlank { "未选择" }}"
                }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ToolIcon(icon = R.drawable.ic_folder)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Txt(text = "输出目录", color = c.fg, size = 15.sp, weight = FontWeight.W600, maxLines = 1)
                    AppIcon(id = R.drawable.ic_down, tint = c.primary, size = 16.dp)
                }
                Txt(
                    text = draft.outputLabel.ifBlank { "未选择，点击选择" },
                    color = c.muted,
                    size = 12.sp,
                    maxLines = 1,
                )
            }
        }
        LinkButton(
            text = "打开目录",
            onClick = vm::openDraftOutputFiles,
            icon = R.drawable.ic_open,
            iconSize = 16.dp,
            iconAtEnd = true,
            size = 13.sp,
            minHeight = 46.dp,
            contentPadding = PaddingValues(horizontal = 4.dp),
        )
    }
}

@Composable
private fun FieldTitleRow(title: String, action: String, onAction: () -> Unit) {
    val c = LocalAppColors.current
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Txt(text = title, color = c.fg, size = 15.sp, weight = FontWeight.W600, maxLines = 1)
        LinkButton(
            text = action,
            onClick = onAction,
            icon = R.drawable.ic_down,
            iconSize = 16.dp,
            iconAtEnd = true,
            size = 13.sp,
            minHeight = 44.dp,
            contentPadding = PaddingValues(horizontal = 5.dp),
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    topBorder: Boolean,
    onToggle: () -> Unit,
) {
    val c = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 63.dp)
            .then(
                if (topBorder) {
                    Modifier.drawBehind {
                        drawLine(
                            color = c.line,
                            start = Offset(0f, 0.5.dp.toPx()),
                            end = Offset(size.width, 0.5.dp.toPx()),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                } else {
                    Modifier
                },
            )
            .pressable(onClick = onToggle)
            .semantics {
                role = Role.Switch
                contentDescription = title
            }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Txt(text = title, color = c.fg, size = 15.sp, weight = FontWeight.W600, maxLines = 1)
            Txt(
                text = subtitle,
                color = c.muted,
                size = 12.sp,
                lineHeight = 17.sp,
            )
        }
        AppSwitch(checked = checked)
    }
}
