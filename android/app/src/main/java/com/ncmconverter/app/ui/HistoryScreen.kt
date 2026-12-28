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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ncmconverter.app.AppViewModel
import com.ncmconverter.app.CoverUtil
import com.ncmconverter.app.HistoryRecord
import com.ncmconverter.app.R
import com.ncmconverter.app.UiState
import com.ncmconverter.app.historyDayLabel
import com.ncmconverter.app.historyTimeLabel

@Composable
fun HistoryScreen(state: UiState, vm: AppViewModel) {
    val c = LocalAppColors.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg)
            .statusBarsPadding(),
    ) {
        PageHead(title = "转换记录", onBack = vm::goHome)
        if (state.history.isEmpty()) {
            EmptyHistory(onBack = vm::goHome)
        } else {
            val now = System.currentTimeMillis()
            // LinkedHashMap keeps "今天" first, then "昨天", then older dates (records are newest-first).
            val groups = state.history.groupBy { historyDayLabel(it.timestamp, now) }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 21.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                groups.forEach { (label, records) ->
                    item(key = "day-$label") {
                        Txt(
                            text = label,
                            modifier = Modifier.padding(top = 20.dp, bottom = 6.dp),
                            color = c.muted,
                            size = 14.sp,
                            weight = FontWeight.W500,
                            maxLines = 1,
                        )
                    }
                    items(records, key = { it.id }) { record ->
                        HistoryRow(record = record, vm = vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(record: HistoryRecord, vm: AppViewModel) {
    val c = LocalAppColors.current
    val cover = remember(record.id, record.coverBase64) { CoverUtil.decodeBase64(record.coverBase64) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 78.dp)
            .pressable { vm.openHistoryRecord(record.id) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverBox(bitmap = cover, size = 48.dp, radius = 10.dp)
        Spacer(Modifier.width(10.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Txt(
                text = "${record.label} · ${record.processed} 首",
                color = c.fg,
                size = 15.sp,
                weight = FontWeight.W600,
                maxLines = 1,
            )
            Txt(
                text = record.summary.ifBlank { record.outputLabel.ifBlank { "已选择文件夹" } },
                color = c.muted,
                size = 12.sp,
                lineHeight = 17.sp,
                maxLines = 2,
            )
        }
        Spacer(Modifier.width(10.dp))
        Txt(
            text = historyTimeLabel(record.timestamp),
            color = c.muted,
            size = 13.sp,
            fontFeatureSettings = "tnum",
            maxLines = 1,
        )
        Spacer(Modifier.width(5.dp))
        AppIcon(id = R.drawable.ic_next, tint = c.muted, size = 16.dp)
    }
}

@Composable
private fun EmptyHistory(onBack: () -> Unit) {
    val c = LocalAppColors.current
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 72.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(84.dp).clip(CircleShape).background(c.pale),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(id = R.drawable.ic_clock_thin, tint = c.primary, size = 41.dp)
            }
            Spacer(Modifier.height(20.dp))
            Txt(text = "暂无转换记录", color = c.fg, size = 17.sp, weight = FontWeight.W600, maxLines = 1)
            Spacer(Modifier.height(10.dp))
            Txt(text = "转换结束后，记录会显示在这里。", color = c.muted, size = 13.sp)
            Spacer(Modifier.height(22.dp))
            Row(
                modifier = Modifier
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(c.pale)
                    .pressable(onClick = onBack)
                    .padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Txt(text = "返回队列", color = c.primary, size = 14.sp, weight = FontWeight.W500, maxLines = 1)
            }
        }
    }
}
