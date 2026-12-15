package com.example.myapplication12.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.CacheCapacity
import com.example.myapplication12.media.PlaybackCache
import java.util.Locale

@Composable
internal fun CacheSettings(clearOnly: Boolean = false) {
    val p = LocalPalette.current
    val cache = PlaybackCache
    LaunchedEffect(Unit) { cache.refresh() }
    val bytes = cache.bytes
    val hasEntries = bytes > 0 || cache.count > 0 || cache.writing || cache.hasLibrary
    if (clearOnly && !hasEntries && !cache.clearing) return
    var confirm by rememberSaveable(hasEntries) { mutableStateOf(false) }
    var editLimit by rememberSaveable { mutableStateOf(false) }
    val size = remember(bytes) {
        when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KiB".format(Locale.getDefault(), bytes / 1024.0)
            bytes < 1024 * CacheCapacity.MB -> "%.1f MB".format(Locale.getDefault(), bytes / CacheCapacity.MB.toDouble())
            else -> "%.2f GB".format(Locale.getDefault(), bytes / (1024.0 * CacheCapacity.MB))
        }
    }
    val ready = !cache.loading && !cache.clearing && !cache.resizing
    val canClear = ready && hasEntries
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.surface2)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (clearOnly) {
            SectionLabel("本地缓存", Modifier.padding(top = 6.dp))
        } else {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                    value = cache.enabled,
                    enabled = !cache.clearing,
                    role = Role.Switch,
                    onValueChange = cache::setEnabled,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("本地缓存", Modifier.weight(1f), color = p.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Switch(checked = cache.enabled, onCheckedChange = null, enabled = !cache.clearing)
            }
            Text(
                if (cache.enabled) "从下次加载歌曲开始边听边存。空间用满后，优先清理最久没听的歌。"
                else "关闭后保留已有音频。歌单记录单独保存在本机。",
                color = p.text2, fontSize = 12.sp, lineHeight = 18.sp,
            )
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clickable(enabled = ready, role = Role.Button, onClickLabel = "调整缓存上限") { editLimit = true },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("缓存上限", Modifier.weight(1f), color = p.text, fontSize = 14.sp)
                Text(CacheCapacity.label(cache.limitMb), color = p.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("›", color = p.accent, fontSize = 21.sp)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when {
                    cache.clearing -> "正在清除…"
                    cache.resizing -> "正在调整缓存…"
                    cache.loading -> "正在统计…"
                    cache.writing -> "正在缓存…\n已缓存 ${cache.count} 首 · $size"
                    cache.count == 0 && cache.partialCount == 0 && cache.hasLibrary -> "已保存歌单记录\n未缓存音频"
                    cache.partialCount > 0 -> "已缓存 ${cache.count} 首 · $size\n另有 ${cache.partialCount} 个片段"
                    else -> "已缓存 ${cache.count} 首 · $size"
                },
                modifier = Modifier.weight(1f), color = p.text, fontSize = 13.sp, lineHeight = 18.sp,
            )
            PillButton("清除缓存", { confirm = true }, active = canClear, enabled = canClear)
        }
    }
    if (!clearOnly && editLimit) {
        CacheLimitDialog(size, onDismiss = { editLimit = false })
    }
    if (confirm && hasEntries) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("清除本地缓存？") },
            text = { Text("将清除本机从各个服务器保存的音频和离线歌单记录。当前播放会继续，服务器上的音乐和歌单会保留。") },
            confirmButton = {
                PillButton("确认清除", { confirm = false; cache.clear() }, primary = true, enabled = canClear)
            },
            dismissButton = { PillButton("取消", { confirm = false }) },
            containerColor = p.surface,
            titleContentColor = p.text,
            textContentColor = p.text2,
        )
    }
}

@Composable
private fun CacheLimitDialog(size: String, onDismiss: () -> Unit) {
    val p = LocalPalette.current
    val cache = PlaybackCache
    var input by rememberSaveable { mutableStateOf(cache.limitMb.toString()) }
    val value = CacheCapacity.parseMb(input)
    val willPrune = value != null && value < cache.limitMb && cache.bytes > value * CacheCapacity.MB
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置缓存上限") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("已用 $size · 默认 ${CacheCapacity.label(CacheCapacity.DEFAULT_MB)}", color = p.text2, fontSize = 14.sp)
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val columns = if (maxWidth < 228.dp || LocalDensity.current.fontScale > 1.2f) 2 else 3
                    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(512, 1024, 2048, 4096, 8192, 16384).chunked(columns).forEach { choices ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                choices.forEach { mb ->
                                    val selected = value == mb
                                    Box(
                                        Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                                            .background(if (selected) p.accent else p.surface2)
                                            .selectable(selected, role = Role.RadioButton) { input = mb.toString() },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(CacheCapacity.label(mb), fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                            color = if (selected) p.onAccent else p.text)
                                    }
                                }
                            }
                        }
                    }
                }
                Text("自定义容量  ·  1 GB = 1024 MB", fontSize = 13.sp, color = p.text2)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PillTextField(input, { input = it }, "输入正整数", Modifier.weight(1f), keyboardType = KeyboardType.Number)
                    Text("MB", fontWeight = FontWeight.Medium, color = p.text)
                }
                Text(
                    when {
                        value == null -> "请输入有效的整数，最小为 1 MB。"
                        willPrune -> "保存后将清理最久没听的歌曲，当前播放会继续。"
                        else -> "按实际使用量占用空间。单首超过上限时仅在线播放。"
                    },
                    color = if (value == null || willPrune) p.accent2 else p.text2,
                    fontSize = 13.sp, lineHeight = 19.sp,
                )
            }
        },
        confirmButton = {
            PillButton(if (willPrune) "保存并清理" else "保存", {
                value?.let(cache::changeLimitMb)
                onDismiss()
            }, primary = true, enabled = value != null && !cache.clearing && !cache.resizing)
        },
        dismissButton = { PillButton("取消", onDismiss) },
        containerColor = p.surface,
        titleContentColor = p.text,
        textContentColor = p.text2,
    )
}
