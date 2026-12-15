package com.example.myapplication12.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.OnlineMusic
import com.example.myapplication12.core.Playlist

@Composable
fun OnlineMusicSheet() {
    val p = LocalPalette.current
    val cloud = OnlineMusic
    var tab by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { cloud.loadSource() }
    LaunchedEffect(cloud.source?.playlists) { if (tab == 1 && cloud.source?.playlists == false) tab = 0 }
    val close = { AppController.onlineSheetOpen = false }
    BottomSheet(onDismiss = close, modifier = Modifier.heightIn(max = 730.dp)) {
        SheetHeader("在线添加", close)
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("找歌曲", "导入歌单", "我的歌单").forEachIndexed { i, title ->
                if (i != 1 || cloud.source?.playlists != false) {
                    PillButton(title, onClick = { tab = i }, active = tab == i, modifier = Modifier.weight(1f))
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState(tab))
                .padding(start = 18.dp, top = 12.dp, end = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (tab == 2) {
                ManagePlaylists()
            } else {
                SourcePicker()
                val single = tab == 0
                val loading = if (single) cloud.searching else cloud.importing
                val perform = { if (single) cloud.search() else cloud.parseImport() }
                val input = if (single) cloud.keyword else cloud.importText
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    PillTextField(input, {
                        if (single) cloud.keyword = it.take(100) else cloud.importText = it.take(1000)
                    }, if (single) "输入歌名或歌手" else "粘贴网易云链接或编号", Modifier.weight(1f),
                        action = ImeAction.Search, onSubmit = perform)
                    PillButton(if (loading) "请稍候" else if (single) "搜索" else "解析", perform,
                        primary = true, enabled = input.isNotBlank() && !loading && cloud.source != null)
                }
                (if (single) cloud.searchError else cloud.importError)?.let { Text(it, color = p.accent2, fontSize = 13.sp) }
                val results = if (single) cloud.searchResults else cloud.importTracks
                if (results.isNotEmpty()) {
                    if (!single) SectionRow("${cloud.importName.take(12)} · ${results.size} 首") {
                        PillButton("清空", cloud::clearImport)
                    }
                    key(tab, results) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 205.dp)
                            .clip(RoundedCornerShape(16.dp)).background(p.surface2)) {
                            items(results) { track ->
                                val selected = single && cloud.selectedTrack?.id == track.id
                                Row(
                                    Modifier.fillMaxWidth()
                                        .background(if (selected) p.accent.copy(alpha = 0.12f) else p.surface2)
                                        .clickable(enabled = single) {
                                            cloud.selectedTrack = track
                                            cloud.singleName = track.defaultLabel
                                        }.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(track.name, color = if (selected) p.accent else p.text,
                                            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(listOf(track.artists, track.album).filter { it.isNotBlank() }.joinToString(" · "),
                                            color = p.text2, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (selected) Text("已选", color = p.accent, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
                if ((single && cloud.selectedTrack != null) || (!single && results.isNotEmpty())) {
                    if (single) {
                        SectionLabel("保存名称")
                        PillTextField(cloud.singleName, { cloud.singleName = it.take(60) },
                            cloud.selectedTrack?.defaultLabel.orEmpty(), Modifier.fillMaxWidth())
                    } else {
                        SectionLabel("批量命名")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("歌名 - 歌手", "歌名", "歌手 - 歌名").forEachIndexed { i, label ->
                                PillButton(label, { cloud.nameTemplate = i }, active = cloud.nameTemplate == i)
                            }
                        }
                    }
                    TargetPlaylistPicker()
                    val qualities = cloud.source?.qualities.orEmpty()
                    if (qualities.size > 1) {
                        SectionLabel("入库音质偏好")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            qualities.forEach { q -> PillButton(qualityLabel(q), { cloud.quality = q }, active = q == cloud.quality) }
                        }
                    }
                    PillButton(if (single) "添加到歌单" else "添加 ${results.size} 首 · 自动跳过重名",
                        { if (single) cloud.startSingle() else cloud.startBatch() }, modifier = Modifier.fillMaxWidth(),
                        primary = true, enabled = !cloud.batchRunning && cloud.source != null && cloud.target() != null)
                }
            }
            if (cloud.batchRunning || cloud.batchSummary.isNotBlank()) CloudProgress()
        }
    }
}

@Composable
private fun SourcePicker() {
    val cloud = OnlineMusic
    val p = LocalPalette.current
    val source = cloud.source
    var expanded by remember { mutableStateOf(false) }
    if (source != null) {
        Box {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(p.surface2)
                .clickable(enabled = cloud.sources.size > 1) { expanded = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    SectionLabel("云端音源")
                    Text(source.name, color = p.text, fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (cloud.sources.size > 1) Text("切换  ▾", color = p.accent, fontSize = 14.sp)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                containerColor = p.surface, shape = RoundedCornerShape(16.dp)) {
                cloud.sources.forEach { item ->
                    DropdownMenuItem(text = {
                        Column {
                            Text((if (item.id == source.id) "✓  " else "") + item.name,
                                fontWeight = FontWeight.Medium,
                                color = if (item.id == source.id) p.accent else p.text)
                            Text(item.qualities.joinToString("  ·  ") { qualityLabel(it) }, color = p.text2,
                                fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }, onClick = { expanded = false; cloud.chooseSource(item) })
                }
            }
        }
    }
    val hint = cloud.sourceError ?: when (source?.id) {
        null -> "正在连接云端…"
        "auto" -> "按所选音质最多尝试三条线路。提交后可关闭应用。"
        else -> "由服务器下载，提交后可关闭应用。实际音质由音源决定。"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(hint, color = if (cloud.sourceError == null) p.text2 else p.accent2,
            fontSize = 13.sp, modifier = Modifier.weight(1f))
        if (cloud.sourceError != null) PillButton("重试", onClick = cloud::loadSource)
    }
}

@Composable
private fun CloudProgress() {
    val cloud = OnlineMusic
    val p = LocalPalette.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.surface2).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (cloud.jobSource.isNotEmpty()) SectionLabel("任务音源 · ${cloud.jobSource}", color = p.accent)
        if (cloud.batchRunning) {
            SectionRow("云端进度  ${cloud.batchDone} / ${cloud.batchTotal}") {
                PillButton("取消任务", cloud::cancel)
            }
            LinearProgressIndicator(progress = { cloud.batchDone.toFloat() / cloud.batchTotal.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth())
            Text(cloud.batchCurrent, color = p.text, fontSize = 13.sp)
        } else Text(cloud.batchSummary, color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        if (cloud.batchLog.isNotEmpty()) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 148.dp)) {
                items(cloud.batchLog.asReversed()) { line ->
                    Text(line, color = if (line.startsWith("失败")) p.accent2 else p.text2, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun ManagePlaylists() {
    val cloud = OnlineMusic
    val p = LocalPalette.current
    var renaming by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(cloud.userId) }
    var deleting by remember { mutableStateOf<Playlist?>(null) }
    SectionRow("账号 · ${cloud.userId}") {
        PillButton(if (renaming) "取消" else "改名", { renaming = !renaming }, enabled = !cloud.batchRunning)
    }
    if (renaming) {
        Text("原歌单仍属于旧账号，改名后会从这里隐藏。", fontSize = 13.sp, color = p.accent2)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PillTextField(name, { name = it.take(20) }, "新账号名", Modifier.weight(1f))
            PillButton("保存", { cloud.renameUser(name); renaming = false }, primary = true, enabled = name.isNotBlank())
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PillTextField(cloud.newPlaylistName, { cloud.newPlaylistName = it.take(24) }, "新歌单名", Modifier.weight(1f))
        PillButton(if (cloud.newPlaylistPublic) "公开" else "私有",
            { cloud.newPlaylistPublic = !cloud.newPlaylistPublic }, active = !cloud.newPlaylistPublic)
        PillButton("创建", cloud::createPlaylist, primary = true, enabled = cloud.newPlaylistName.isNotBlank())
    }
    if (cloud.playlistOpMessage.isNotEmpty()) Text(cloud.playlistOpMessage, color = p.text2, fontSize = 13.sp)
    cloud.myPlaylists().forEach { pl ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${pl.name} · ${playlistCountText(pl)}", modifier = Modifier.weight(1f), color = p.text)
            Tag(if (pl.isPublic) "公开" else "私有", if (pl.isPublic) p.accent else p.accent2)
            PillButton("删除", { deleting = pl }, enabled = !cloud.batchRunning)
        }
    }
    deleting?.let { pl ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除「${pl.name}」？") },
            text = { Text("歌单和其中的 ${pl.displayCount} 首歌曲都会永久删除。") },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
            confirmButton = { TextButton(onClick = { deleting = null; cloud.deletePlaylist(pl.id) }) {
                Text("确认删除", color = p.accent2)
            } })
    }
}

@Composable
private fun TargetPlaylistPicker() {
    val p = LocalPalette.current
    var expanded by remember { mutableStateOf(false) }
    val options = OnlineMusic.uploadablePlaylists()
    val selected = OnlineMusic.target()
    val label = selected?.let { "${it.name}（${playlistCountText(it)}${if (it.isUserPlaylist) if (it.isPublic) " · 公开" else " · 私有" else ""}）" }
        ?: "未选择"

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel("目标歌单")
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.surface2)
                    .border(1.dp, p.border, RoundedCornerShape(10.dp))
                    .clickable { expanded = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = label, color = p.text, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
                Text("▾", color = p.text2, fontSize = 13.sp)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { pl ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                "${if (pl.isUserPlaylist) "[我的]" else "[服务器]"} ${pl.name}（${playlistCountText(pl)}）" +
                                    if (pl.isUserPlaylist && !pl.isPublic) " 私有" else "",
                                color = if (pl.id == OnlineMusic.targetPlaylistId) p.accent else p.text,
                                fontSize = 13.sp,
                                maxLines = 1,
                            )
                        },
                        onClick = {
                            expanded = false
                            OnlineMusic.targetPlaylistId = pl.id
                        },
                    )
                }
            }
        }
    }
}

private fun playlistCountText(pl: Playlist): String = "${pl.displayCount} 首"

private fun qualityLabel(q: String): String = when (q) {
    "standard" -> "可用音质"
    "128k" -> "标准"
    "192k" -> "较高"
    "320k" -> "极高"
    "flac" -> "无损"
    "flac24bit" -> "Hi-Res"
    "hires" -> "Hi-Res"
    "atmos" -> "全景声"
    "master" -> "母带"
    else -> q
}
