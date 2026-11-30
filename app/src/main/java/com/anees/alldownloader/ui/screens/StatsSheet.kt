package com.anees.alldownloader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anees.alldownloader.data.HistoryStore
import com.anees.alldownloader.data.Kind
import com.anees.alldownloader.data.Status
import com.anees.alldownloader.ui.components.Cell
import com.anees.alldownloader.ui.components.Gap
import com.anees.alldownloader.ui.components.Section
import com.anees.alldownloader.ui.components.Separator
import com.anees.alldownloader.ui.components.fmtBytes
import com.anees.alldownloader.ui.theme.AppTheme
import com.anees.alldownloader.ui.theme.TextStyles
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width

/** Download totals from the library (finished files) plus the failed count. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsSheet(onDismiss: () -> Unit) {
    val c = AppTheme.c
    val all by HistoryStore.items.collectAsStateWithLifecycle()
    val done = remember(all) { all.filter { it.status == Status.DONE } }
    val failed = remember(all) { all.count { it.status == Status.FAILED } }
    val now = System.currentTimeMillis()
    val week = done.count { now - it.finishedAt < 7 * 86_400_000L }
    val month = done.count { now - it.finishedAt < 30 * 86_400_000L }
    val sites = remember(done) {
        done.groupBy { it.site.ifBlank { "Other" } }.map { (k, v) -> Triple(k, v.size, v.sumOf { it.sizeBytes }) }
            .sortedByDescending { it.second }.take(5)
    }
    val uploaders = remember(done) {
        done.filter { !it.uploader.isNullOrBlank() }.groupBy { it.uploader!! }.map { (k, v) -> Triple(k, v.size, v.sumOf { it.sizeBytes }) }
            .sortedByDescending { it.second }.take(5)
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = c.groupedBg,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text("Stats", style = TextStyles.title2, color = c.label, modifier = Modifier.padding(horizontal = 24.dp))
            Gap(14.dp)
            Section("Overall") {
                Cell("Files", value = done.size.toString())
                Separator()
                Cell("Total size", value = fmtBytes(done.sumOf { it.sizeBytes }))
                Separator()
                Cell("This week", value = week.toString())
                Separator()
                Cell("This month", value = month.toString())
                Separator()
                Cell("Failed", value = failed.toString())
            }
            Gap(18.dp)
            Section("By type") {
                Kind.entries.forEachIndexed { i, k ->
                    if (i > 0) Separator()
                    val items = done.filter { it.kind == k }
                    Cell(k.label, value = countSize(items.size, items.sumOf { it.sizeBytes }))
                }
            }
            if (sites.isNotEmpty()) {
                Gap(18.dp)
                Section("Top sites") {
                    val max = sites.maxOf { it.second }.toFloat()
                    sites.forEachIndexed { i, (name, n, b) ->
                        if (i > 0) Separator()
                        BarRow(name, countSize(n, b), n / max)
                    }
                }
            }
            if (uploaders.isNotEmpty()) {
                Gap(18.dp)
                Section("Top uploaders") {
                    uploaders.forEachIndexed { i, (name, n, b) ->
                        if (i > 0) Separator()
                        Cell(name, value = countSize(n, b))
                    }
                }
            }
        }
    }
}

@Composable
private fun BarRow(name: String, value: String, frac: Float) {
    val c = AppTheme.c
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, style = TextStyles.body, color = c.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(value, style = TextStyles.subhead, color = c.secondary, maxLines = 1)
        }
        Gap(6.dp)
        Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(c.fill)) {
            Box(Modifier.fillMaxWidth(frac.coerceIn(0.03f, 1f)).height(6.dp).clip(CircleShape).background(c.accent))
        }
    }
}

/** "3 · 12 MB", or just "3" when there's no size to show. */
private fun countSize(n: Int, bytes: Long): String = if (bytes > 0) "$n · ${fmtBytes(bytes)}" else "$n"
