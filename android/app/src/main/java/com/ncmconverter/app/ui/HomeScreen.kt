package com.ncmconverter.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ncmconverter.app.AppViewModel
import com.ncmconverter.app.QueueItem
import com.ncmconverter.app.QueueStatus
import com.ncmconverter.app.R
import com.ncmconverter.app.UiState
import com.ncmconverter.app.displayTitle
import java.util.Locale

@Composable
fun HomeScreen(
    state: UiState,
    vm: AppViewModel,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
) {
    val c = LocalAppColors.current
    val listState = rememberLazyListState()
    LaunchedEffect(state.scrollQueueTick) {
        if (state.scrollQueueTick > 0 && state.queue.isNotEmpty()) {
            listState.animateScrollToItem(state.queue.lastIndex)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        HomeHeader(state, vm)
        HeroBanner(state, onPickFiles, onPickFolder)
        QueueToolbar(state, vm)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.queue.isEmpty()) {
                EmptyQueue(onPickFiles)
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(start = 21.dp, end = 18.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    itemsIndexed(state.queue, key = { _, item -> item.id }) { index, item ->
                        QueueRow(index = index, item = item, state = state, vm = vm)
                    }
                }
            }
        }
        HomeFooter(state, vm)
    }
}

@Composable
private fun HomeHeader(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = 21.dp, end = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Txt(
            text = "NCM 转换器",
            modifier = Modifier.weight(1f),
            color = c.fg,
            size = 21.sp,
            weight = FontWeight.W700,
            letterSpacing = (-0.55).sp,
            maxLines = 1,
        )
        HeaderIconButton(
            icon = if (state.dark) R.drawable.ic_sun else R.drawable.ic_moon,
            contentDescription = if (state.dark) "浅色模式" else "深色模式",
            onClick = vm::toggleTheme,
        )
        HeaderIconButton(icon = R.drawable.ic_clock, contentDescription = "转换记录", onClick = vm::openHistory)
        HeaderIconButton(icon = R.drawable.ic_gear, contentDescription = "转换设置", onClick = vm::openSettings)
    }
}

@Composable
private fun HeroBanner(state: UiState, onPickFiles: () -> Unit, onPickFolder: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 17.dp)
            .clip(RoundedCornerShape(23.dp)),
    ) {
        Image(
            painter = painterResource(R.drawable.banner_bg),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
        val job = state.job
        when {
            job != null -> JobBanner(job)
            state.importing -> BusyBanner(state.importingText)
            else -> NormalBanner(onPickFiles, onPickFolder)
        }
    }
}

@Composable
private fun NormalBanner(onPickFiles: () -> Unit, onPickFolder: () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 19.dp, vertical = 20.dp)) {
        Txt(
            text = "添加音乐",
            color = Color.White,
            size = 25.sp,
            weight = FontWeight.W700,
            letterSpacing = 0.2.sp,
            lineHeight = 33.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(5.dp))
        Txt(
            text = "支持 NCM、MP3 和 FLAC",
            color = Color(0xFFE2EEFF),
            size = 12.sp,
            weight = FontWeight.W400,
            letterSpacing = 0.1.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            BannerButton(text = "选择文件", icon = R.drawable.ic_file, primary = true, onClick = onPickFiles)
            BannerButton(text = "选择文件夹", icon = R.drawable.ic_add_folder, primary = false, onClick = onPickFolder)
        }
    }
}

@Composable
private fun BannerButton(text: String, icon: Int, primary: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(13.dp)
    val bg = if (primary) Color.White else Color(0x20FFFFFF)
    val fg = if (primary) Color(0xFF235DEF) else Color.White
    Row(
        modifier = Modifier
            .height(42.dp)
            .clip(shape)
            .background(bg)
            .then(if (primary) Modifier else Modifier.drawBehind {
                drawRoundRect(
                    color = Color(0x7AFFFFFF),
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(13.dp.toPx()),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()),
                )
            })
            .pressable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(id = icon, tint = fg, size = 17.dp)
        Spacer(Modifier.width(7.dp))
        Txt(text = text, color = fg, size = 14.sp, weight = FontWeight.W600, maxLines = 1)
    }
}

@Composable
private fun JobBanner(job: com.ncmconverter.app.JobState) {
    val total = job.total.coerceAtLeast(1)
    val pct = (100 * job.done / total).coerceIn(0, 100)
    val fraction by animateFloatAsState(
        targetValue = job.done.toFloat() / total,
        animationSpec = tween(280),
        label = "conversionProgress",
    )
    Column(modifier = Modifier.padding(horizontal = 19.dp, vertical = 20.dp)) {
        Txt(
            text = if (job.stopping) "正在停止…" else "正在转换 $pct%",
            color = Color.White,
            size = 25.sp,
            weight = FontWeight.W700,
            letterSpacing = 0.2.sp,
            lineHeight = 33.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(5.dp))
        Txt(
            text = "${job.done} / ${job.total} 首 · 转换中",
            color = Color(0xFFE2EEFF),
            size = 12.sp,
            weight = FontWeight.W400,
            letterSpacing = 0.1.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(20.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .height(6.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x42FFFFFF)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .height(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White),
            )
        }
    }
}

@Composable
private fun BusyBanner(text: String) {
    val transition = rememberInfiniteTransition(label = "importBusy")
    val slide by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "importSlide",
    )
    Column(modifier = Modifier.padding(horizontal = 19.dp, vertical = 20.dp)) {
        Txt(
            text = "正在读取…",
            color = Color.White,
            size = 25.sp,
            weight = FontWeight.W700,
            letterSpacing = 0.2.sp,
            lineHeight = 33.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(5.dp))
        Txt(
            text = text.ifBlank { "正在获取歌曲信息与封面…" },
            color = Color(0xFFE2EEFF),
            size = 12.sp,
            weight = FontWeight.W400,
            letterSpacing = 0.1.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(20.dp))
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth(0.8f)
                .height(6.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0x42FFFFFF)),
        ) {
            val barWidth = maxWidth * 0.32f
            Box(
                modifier = Modifier
                    .offset(x = barWidth * 3.1f * slide - barWidth)
                    .width(barWidth)
                    .height(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White),
            )
        }
    }
}

@Composable
private fun QueueToolbar(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val n = state.queue.size
    val pending = state.queue.count { it.status == QueueStatus.PENDING }
    val failed = state.queue.count { it.status == QueueStatus.FAILED }
    val job = state.job
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 21.dp, end = 21.dp)
            .padding(top = 9.dp)
            .heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.managing) {
            Txt(
                text = "已选 ${state.selected.size} 首",
                modifier = Modifier.weight(1f),
                color = c.fg,
                size = 18.sp,
                weight = FontWeight.W700,
                letterSpacing = (-0.4).sp,
                maxLines = 1,
            )
            LinkButton(
                text = if (state.selected.size == n && n > 0) "取消全选" else "全选",
                onClick = vm::toggleSelectAll,
            )
            LinkButton(text = "完成", onClick = vm::exitManage)
        } else {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.Bottom,
            ) {
                Txt(
                    text = "转换队列",
                    color = c.fg,
                    size = 18.sp,
                    weight = FontWeight.W700,
                    letterSpacing = (-0.4).sp,
                    maxLines = 1,
                )
                Spacer(Modifier.width(8.dp))
                Txt(
                    text = "$n 首",
                    modifier = Modifier.padding(bottom = 1.dp),
                    color = c.muted,
                    size = 13.sp,
                    weight = FontWeight.W500,
                    maxLines = 1,
                )
            }
            if (job != null) {
                Txt(
                    text = "${job.done} / $n",
                    color = c.muted,
                    size = 13.sp,
                    maxLines = 1,
                )
            } else {
                if (failed > 0 && pending > 0) {
                    LinkButton(text = "重试失败 ($failed)", onClick = vm::retryFailed)
                }
                if (n > 0) {
                    LinkButton(text = "管理", onClick = vm::toggleManage)
                }
            }
        }
    }
}

@Composable
private fun QueueRow(index: Int, item: QueueItem, state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val rowHeight = 72.dp
    val artSize = 50.dp
    val managing = state.managing
    val job = state.job
    val selected = item.id in state.selected
    val showTag = item.hasLocalLyrics && item.status == QueueStatus.PENDING && state.settings.lyrics
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = rowHeight)
            .drawBehind {
                if (index > 0) {
                    val y = 0.5.dp.toPx()
                    drawLine(
                        color = c.line,
                        start = Offset((artSize + 42.dp).toPx(), y),
                        end = Offset(size.width - 3.dp.toPx(), y),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = rowHeight)
                .pressable {
                    if (managing) vm.togglePick(item.id) else vm.openInfo(item.id)
                }
                .padding(end = if (managing || job != null) 0.dp else 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (managing) {
                Ring(checked = selected)
            } else {
                Box(modifier = Modifier.width(20.dp), contentAlignment = Alignment.Center) {
                    Txt(
                        text = String.format(Locale.US, "%02d", index + 1),
                        color = c.muted,
                        size = 13.sp,
                        weight = FontWeight.W500,
                        fontFeatureSettings = "tnum",
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.width(11.dp))
            CoverBox(bitmap = item.cover, size = artSize, radius = 10.dp)
            Spacer(Modifier.width(11.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Txt(
                        text = item.displayTitle(),
                        modifier = Modifier.weight(1f, fill = false),
                        color = c.fg,
                        size = 16.sp,
                        weight = FontWeight.W600,
                        letterSpacing = (-0.2).sp,
                        lineHeight = 20.sp,
                        maxLines = 1,
                    )
                    if (showTag) LyricTag()
                }
                Txt(
                    text = item.desc,
                    color = c.muted,
                    size = 12.5.sp,
                    weight = FontWeight.W400,
                    lineHeight = 17.sp,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(11.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FormatBadge(item.sourceKind)
                StateLabel(item.status)
            }
        }
        if (!managing && job == null) {
            Box(
                modifier = Modifier
                    .offset(x = 11.dp)
                    .size(46.dp, 48.dp)
                    .pressable { vm.openRowMenu(item.id) }
                    .semantics {
                        role = Role.Button
                        contentDescription = "管理 ${item.displayTitle()}"
                    },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(id = R.drawable.ic_more, tint = c.muted, size = 20.dp)
            }
        }
    }
}

@Composable
private fun StateLabel(status: QueueStatus) {
    val c = LocalAppColors.current
    val color = when (status) {
        QueueStatus.PENDING -> c.muted
        QueueStatus.RUNNING -> c.primary
        QueueStatus.OK -> c.ok
        QueueStatus.PARTIAL, QueueStatus.SKIPPED -> c.warning
        QueueStatus.FAILED -> c.danger
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (status == QueueStatus.RUNNING) {
            SpinningIcon(id = R.drawable.ic_spin, tint = color, size = 12.dp)
        }
        Txt(text = status.label, color = color, size = 11.5.sp, weight = FontWeight.W500, maxLines = 1)
    }
}

@Composable
private fun HomeFooter(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    val n = state.queue.size
    val pending = state.queue.count { it.status == QueueStatus.PENDING }
    val failed = state.queue.count { it.status == QueueStatus.FAILED }
    val job = state.job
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 19.dp, end = 19.dp, top = 13.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                state.managing -> {
                    AppButton(
                        text = "清空队列",
                        modifier = Modifier.weight(0.73f),
                        kind = AppButtonKind.DESTRUCTIVE,
                        onClick = vm::requestClear,
                    )
                    AppButton(
                        text = "移除所选 (${state.selected.size})",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.PRIMARY,
                        enabled = state.selected.isNotEmpty(),
                        icon = R.drawable.ic_remove,
                        onClick = vm::removeSelected,
                    )
                }
                job != null -> {
                    AppButton(
                        text = if (job.stopping) "正在停止…" else "停止转换",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.SECONDARY,
                        enabled = !job.stopping,
                        onClick = vm::stopConversion,
                    )
                }
                pending > 0 || n == 0 -> {
                    AppButton(
                        text = "开始转换" + if (pending > 0) " ($pending)" else "",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.PRIMARY,
                        enabled = pending > 0 && !state.importing,
                        icon = R.drawable.ic_swap_bold,
                        onClick = vm::startConversion,
                    )
                }
                failed > 0 -> {
                    AppButton(
                        text = "重试失败 ($failed)",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.PRIMARY,
                        icon = R.drawable.ic_retry_bold,
                        onClick = vm::retryFailed,
                    )
                }
                else -> {
                    AppButton(
                        text = "打开输出目录",
                        modifier = Modifier.weight(1f),
                        kind = AppButtonKind.PRIMARY,
                        icon = R.drawable.ic_folder_bold,
                        onClick = vm::openSavedOutputFiles,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyQueue(onPickFiles: () -> Unit) {
    val c = LocalAppColors.current
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        ) {
            AppIcon(id = R.drawable.ic_music_thin, tint = c.primary, size = 46.dp)
            Spacer(Modifier.height(8.dp))
            Txt(text = "还没有添加音乐", color = c.fg, size = 17.sp, weight = FontWeight.W600, maxLines = 1)
            Txt(text = "选择文件，或一次导入整个文件夹", color = c.muted, size = 13.sp)
            LinkButton(
                text = "选择文件",
                onClick = onPickFiles,
                color = c.primary,
                size = 14.sp,
                weight = FontWeight.W500,
                contentPadding = PaddingValues(horizontal = 14.dp),
            )
        }
    }
}
