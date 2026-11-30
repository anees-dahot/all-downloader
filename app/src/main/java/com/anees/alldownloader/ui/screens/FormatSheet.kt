package com.anees.alldownloader.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.anees.alldownloader.data.FormatOption
import com.anees.alldownloader.data.MediaInfo
import com.anees.alldownloader.ui.components.Gap
import com.anees.alldownloader.ui.components.HGap
import com.anees.alldownloader.ui.components.PillButton
import com.anees.alldownloader.ui.components.Separator
import com.anees.alldownloader.ui.components.TextAction
import com.anees.alldownloader.ui.components.fmtBytes
import com.anees.alldownloader.ui.components.pressable
import com.anees.alldownloader.ui.components.rememberHaptics
import com.anees.alldownloader.ui.components.rowPress
import com.anees.alldownloader.ui.theme.AppTheme
import com.anees.alldownloader.ui.theme.TextStyles

private const val NONE = "none"

private fun codec(c: String?) = c?.substringBefore('.')?.takeIf { it != "none" }

private fun videoLine(f: FormatOption) = listOfNotNull(
    if (f.height > 0) "${f.height}p${if (f.fps > 30) f.fps.toString() else ""}" else f.note,
    codec(f.vcodec), f.ext.takeIf { it.isNotEmpty() }, if (f.hasAudio) "with audio" else null,
    f.sizeBytes?.let { "≈ ${fmtBytes(it)}" },
).joinToString(" · ")

private fun audioLine(f: FormatOption) = listOfNotNull(
    f.language ?: f.note?.takeIf { it.isNotBlank() } ?: "Audio",
    if (f.abr > 0) "${f.abr}k" else null, codec(f.acodec), f.ext.takeIf { it.isNotEmpty() },
    f.sizeBytes?.let { "≈ ${fmtBytes(it)}" },
).joinToString(" · ")

/** Pick exact video/audio streams and subtitle languages. Apply returns a yt-dlp -f selector (or null for auto). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FormatSheet(info: MediaInfo, formatId: String?, subLangs: Set<String>, onApply: (String?, Set<String>) -> Unit, onDismiss: () -> Unit) {
    val c = AppTheme.c
    val h = rememberHaptics()
    val videos = remember(info) { info.formats.filter { it.hasVideo }.sortedWith(compareByDescending<FormatOption> { it.height }.thenByDescending { it.fps }.thenByDescending { it.sizeBytes ?: 0L }) }
    val audios = remember(info) { info.formats.filter { !it.hasVideo && it.hasAudio }.sortedByDescending { it.abr } }
    // Restore the current choice from "137+140" / "140".
    val parts = formatId?.split("+").orEmpty()
    var video by remember { mutableStateOf<String?>(parts.firstOrNull { p -> videos.any { it.id == p } } ?: if (formatId != null && parts.all { p -> audios.any { it.id == p } }) NONE else null) }
    var audio by remember { mutableStateOf<String?>(parts.firstOrNull { p -> audios.any { it.id == p } }) }
    var subs by remember { mutableStateOf(subLangs) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = c.groupedBg) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text("Advanced", style = TextStyles.headline, color = c.label, modifier = Modifier.padding(horizontal = 20.dp))
            Text("Auto picks the best match for your quality.", style = TextStyles.footnote, color = c.secondary, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
            if (videos.isNotEmpty() || audios.isNotEmpty()) {
                Gap(12.dp)
                SheetGroup("Video") {
                    Pick("Auto", null, video == null) { video = null }
                    if (audios.isNotEmpty()) { Separator(); Pick("None (audio only)", null, video == NONE) { video = NONE } }
                    videos.forEach { f -> Separator(); Pick(videoLine(f), null, video == f.id) { video = f.id } }
                }
            }
            if (audios.isNotEmpty()) {
                Gap(16.dp)
                SheetGroup("Audio") {
                    Pick("Auto", null, audio == null) { audio = null }
                    audios.forEach { f -> Separator(); Pick(audioLine(f), null, audio == f.id) { audio = f.id } }
                }
            }
            if (info.subtitleLangs.isNotEmpty()) {
                Gap(16.dp)
                Text("SUBTITLES", style = TextStyles.footnote, color = c.secondary, modifier = Modifier.padding(start = 36.dp, bottom = 7.dp))
                FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    info.subtitleLangs.forEach { l ->
                        val on = l in subs
                        Text(
                            l, style = TextStyles.subhead.copy(fontWeight = FontWeight.SemiBold), color = if (on) Color.White else c.label,
                            modifier = Modifier.clip(CircleShape).background(if (on) c.accent else c.card)
                                .pressable { h.tap(); subs = if (on) subs - l else subs + l }.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
                Text("Chosen languages are embedded in the video.", style = TextStyles.footnote, color = c.secondary, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            }
            Gap(16.dp)
            PillButton("Apply", {
                h.confirm()
                val a = audio
                val id = when (video) {
                    NONE -> a ?: "ba"
                    null -> a?.let { "bv*+$it" }
                    else -> {
                        val v = videos.first { it.id == video }
                        if (v.hasAudio) v.id else "${v.id}+${a ?: "ba"}"
                    }
                }
                onApply(id, subs)
            }, Modifier.fillMaxWidth().padding(horizontal = 20.dp))
            if (formatId != null || subLangs.isNotEmpty()) TextAction("Reset to Auto", { onApply(null, emptySet()) }, Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
        }
    }
}

@Composable
private fun SheetGroup(title: String, content: @Composable () -> Unit) {
    val c = AppTheme.c
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text(title.uppercase(), style = TextStyles.footnote, color = c.secondary, modifier = Modifier.padding(start = 16.dp, bottom = 7.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.card)) { content() }
    }
}

@Composable
private fun Pick(label: String, sub: String?, on: Boolean, onClick: () -> Unit) {
    val c = AppTheme.c
    val h = rememberHaptics()
    Row(Modifier.fillMaxWidth().rowPress { h.tap(); onClick() }.padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = TextStyles.body, color = c.label)
            if (sub != null) Text(sub, style = TextStyles.footnote, color = c.secondary)
        }
        HGap(12.dp)
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (on) Icon(Icons.Rounded.Check, null, tint = c.accent, modifier = Modifier.size(20.dp))
        }
    }
}
