package com.example.myapplication12.ui

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.myapplication12.R
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.net.ListenTogether
import com.example.myapplication12.media.LrcParser
import com.example.myapplication12.media.ListeningEffects
import com.example.myapplication12.media.PlaybackCache
import com.example.myapplication12.core.OnlineMusic
import com.example.myapplication12.media.PlayerController

/** 窄屏纵向排列专辑与播放控制，宽屏并排展示。 */
@Composable
fun PlayerScreen() {
    if (AppController.serverAddress.isBlank()) {
        ServerSetup()
        return
    }
    val p = LocalPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.bg),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().imePadding()
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Header()
            PlayerCard()
            Panel {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("音乐库", color = p.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    PillButton(if (OnlineMusic.batchRunning) "云端 ${OnlineMusic.batchDone}/${OnlineMusic.batchTotal}" else "在线添加", onClick = { AppController.onlineSheetOpen = true }, active = true)
                }
                PlaylistBlock()
                SearchBlock()
            }
            Panel { VideoBlock() }
            Spacer(Modifier.height(10.dp))
        }

        if (AppController.serverSheetOpen) ServerSheet()
        if (AppController.songSheetOpen) SongSheet()
        if (AppController.listenSheetOpen) ListenSheet()
        if (AppController.shareSheetOpen) ShareSheet()
        if (AppController.diagSheetOpen) DiagSheet(onDismiss = { AppController.diagSheetOpen = false })
        if (AppController.onlineSheetOpen) OnlineMusicSheet()
    }
}

@Composable
internal fun RecordMark(modifier: Modifier = Modifier) {
    AppController.placeholderImage?.let { image ->
        Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = modifier.clip(RoundedCornerShape(28)))
    }
}

@Composable
private fun Header() {
    val p = LocalPalette.current
    Row(
        modifier = Modifier.widthIn(max = 960.dp).fillMaxWidth().padding(top = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RecordMark(Modifier.size(36.dp))
            Text("caih 音乐", color = p.text, fontSize = 23.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        PillButton(
            text = if (p.isDark) "切换浅色" else "切换深色",
            onClick = AppController::toggleDarkMode,
        )
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    val p = LocalPalette.current
    Surface(
        modifier = Modifier.widthIn(max = 960.dp).fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = p.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, p.border),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun PlayerCard() {
    Panel {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 640.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { CoverBlock() }
                    Column(Modifier.weight(1.25f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SongPickerBlock()
                        ProgressBlock()
                        TransportBlock()
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CoverBlock()
                    SongPickerBlock()
                    ProgressBlock()
                    TransportBlock()
                }
            }
        }
        ControlsBlock()
        LyricsBlock()
    }
}

@Composable
private fun CoverBlock() {
    val p = LocalPalette.current
    val cover = AppController.coverForDisplay
    Box(
        Modifier.fillMaxWidth().heightIn(max = 248.dp).aspectRatio(1.85f)
            .clip(RoundedCornerShape(16.dp))
            .background(Brush.linearGradient(listOf(p.surface2, p.accent.copy(alpha = 0.23f)))),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.12f)
            Image(
                bitmap = cover,
                contentDescription = if (AppController.coverImage == null) null else "专辑封面",
                contentScale = ContentScale.Fit,
                modifier = Modifier.padding(12.dp).fillMaxHeight().aspectRatio(1f)
                    .shadow(5.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)),
            )
        }
    }
}

// --------------------------------------------------------------------- 歌词

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LyricsBlock() {
    val p = LocalPalette.current
    val lyrics = AppController.lyrics
    val song = PlayerController.currentSong ?: return
    val loading = AppController.lyricsLoading
    val message = AppController.lyricMessage
    val plain = AppController.plainLyrics
    if (lyrics.isEmpty() && plain == null && !loading && message.isEmpty()) return
    var search by remember(song.url) { mutableStateOf(false) }
    if (search) LyricSearchDialog(song, onDismiss = { search = false }, onChosen = {
        search = false
        AppController.useMatchedLyrics(song, it)
    })
    if (lyrics.isEmpty()) {
        Column(
            Modifier.fillMaxWidth().background(p.surface2, RoundedCornerShape(16.dp)).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SectionLabel(if (plain == null) "歌词" else "歌词 · 纯文本")
            if (plain != null) {
                key(song.url) {
                    Text(plain, modifier = Modifier.fillMaxWidth().heightIn(max = 230.dp)
                        .verticalScroll(rememberScrollState()), color = p.text, fontSize = 16.sp, lineHeight = 27.sp)
                }
            }
            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = p.accent, strokeWidth = 2.dp)
                    Text("正在加载歌词…", color = p.text2, fontSize = 14.sp)
                }
            } else {
                if (message.isNotBlank()) Text(message, color = p.text2, fontSize = 14.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("重新加载", AppController::retryLyrics)
                    PillButton("联网找词", { search = true }, active = true)
                }
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { AppController.showLyricDebug = !AppController.showLyricDebug },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("歌词")
            Text(
                text = if (AppController.showLyricDebug) "收起校准 ▴" else "校准歌词 ▾",
                color = p.text2,
                fontSize = 11.sp,
            )
        }
        LyricsView(
            lines = lyrics,
            positionSec = PlayerController.positionSec,
            offsetSec = AppController.lyricOffsetSec,
        )
        if (AppController.showLyricDebug) {
            // 歌词对齐校准：设备输出延迟（尤其蓝牙）或歌词版本不匹配时，用户自己就能校到严丝合缝
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "偏移 ${"%+.1f".format(AppController.lyricOffsetSec)}s",
                    color = p.accent2,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 8.dp, end = 2.dp),
                )
                PillButton(text = "−0.5s", onClick = { AppController.adjustLyricOffset(-0.5f) })
                PillButton(text = "−0.1s", onClick = { AppController.adjustLyricOffset(-0.1f) })
                PillButton(text = "+0.1s", onClick = { AppController.adjustLyricOffset(0.1f) })
                PillButton(text = "+0.5s", onClick = { AppController.adjustLyricOffset(0.5f) })
                PillButton(text = "归零", onClick = { AppController.resetLyricOffset() })
                PillButton(text = "联网找词", onClick = { search = true })
                PillButton(text = if (loading) "加载中…" else "重新加载",
                    enabled = !loading, onClick = AppController::retryLyrics)
            }

            Text(
                text = AppController.lyricDebugText(),
                color = p.text2,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

// --------------------------------------------------------------------- 选歌入口

@Composable
private fun SongPickerBlock() {
    val p = LocalPalette.current
    val song = PlayerController.currentSong
    val status = when {
        PlayerController.isPlaying -> "正在播放"
        PlayerController.canPause -> "正在加载"
        PlayerController.lastError != null -> "播放失败"
        PlayerController.isPrepared -> "已暂停"
        song != null && AppController.offlineLibrary && !AppController.scanning -> when {
            PlaybackCache.isCached(song) -> "离线可播"
            PlaybackCache.isPartial(song) -> "本地片段"
            else -> "音频需联网"
        }
        song != null -> "待播放"
        AppController.loadingPlaylistId != null -> "正在加载歌单"
        AppController.scanning -> "正在查找歌单"
        else -> "暂无歌曲"
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val playlist = PlayerController.playlistLabel
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (playlist.isBlank()) status else "$status · $playlist",
                    modifier = Modifier.weight(1f, fill = false),
                    color = p.accent, fontWeight = FontWeight.Medium, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (PlaybackCache.usingLocal) Tag(if (PlaybackCache.usingPartial) "本地片段" else "本地播放", p.accent)
            }
            Text(song?.name ?: "尚未选择歌曲", color = p.text, fontSize = 24.sp, lineHeight = 30.sp,
                fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (song != null) {
            PillButton("选歌", onClick = { AppController.songSheetOpen = true })
        } else if (AppController.loadingPlaylistId == null && !AppController.scanning) {
            PillButton("刷新歌单", onClick = AppController::rescan)
        }
    }
}

@Composable
private fun TransportBlock() {
    val p = LocalPalette.current
    val canPause = PlayerController.canPause
    val enabled = PlayerController.currentSong != null
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportButton(R.drawable.ic_transport_previous, "上一曲", enabled) { PlayerController.prev() }
        IconButton(
            enabled = enabled,
            onClick = {
                PlayerController.togglePlay()
                AppController.onUserTransportAction()
            },
            modifier = Modifier.size(60.dp).background(if (enabled) p.accent else p.surface2, CircleShape),
        ) {
            Icon(painterResource(if (canPause) R.drawable.ic_transport_pause else R.drawable.ic_transport_play),
                if (canPause) "暂停" else "播放", Modifier.size(30.dp), tint = if (enabled) p.onAccent else p.text2)
        }
        TransportButton(R.drawable.ic_transport_next, "下一曲", enabled) { PlayerController.next() }
    }
}

@Composable
private fun TransportButton(icon: Int, label: String, enabled: Boolean, action: () -> Unit) {
    val p = LocalPalette.current
    IconButton(
        enabled = enabled,
        onClick = {
            action()
            AppController.onUserTransportAction()
        },
        modifier = Modifier.size(48.dp).background(p.surface2, CircleShape),
    ) {
        Icon(painterResource(icon), label, tint = if (enabled) p.text else p.text2)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsBlock() {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var soundOpen by rememberSaveable { mutableStateOf(false) }
    if (soundOpen) SoundSheet(onClose = { soundOpen = false })
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PillButton(if (ListenTogether.unread > 0) "一起听 · ${ListenTogether.unread}" else "一起听", active = ListenTogether.roomId != null, onClick = { AppController.listenSheetOpen = true })
        PillButton("音效", active = ListeningEffects.active, onClick = { soundOpen = true })
        PillButton("分享", onClick = AppController::openShareSheet)
        PillButton("播放设置", active = settingsOpen, onClick = { settingsOpen = !settingsOpen })
    }
    if (!settingsOpen) return
    ServerSettingsRow()
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PillButton("随机播放", active = PlayerController.isShuffle, onClick = {
            PlayerController.toggleShuffle()
            AppController.onUserTransportAction()
        })
        PillButton("单曲循环", active = PlayerController.isLoop, onClick = {
            PlayerController.toggleLoop()
            AppController.onUserTransportAction()
        })
    }
    SectionLabel("播放流量")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("auto" to "自动", "lite" to "省流", "original" to "原文件").forEach { (mode, label) ->
            PillButton(label, { PlayerController.chooseStreamMode(mode) }, Modifier.weight(1f),
                active = mode == PlayerController.streamMode)
        }
    }
    Text("下次加载歌曲时生效。自动模式由服务器按负载压缩，计费网络和卡顿重连时优先省流。选原文件可保留入库音质。",
        color = LocalPalette.current.text2, fontSize = 12.sp, lineHeight = 18.sp)
    CacheSettings()
    SpeedBlock()
}

// --------------------------------------------------------------------- 搜索

@Composable
private fun SearchBlock() {
    val p = LocalPalette.current
    val query = AppController.searchQuery
    val results = remember(query, PlayerController.songs) { AppController.filteredSongs(query) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PillTextField(
            value = query,
            onValueChange = { AppController.searchQuery = it },
            placeholder = "搜索歌曲（仅限当前歌单）",
            modifier = Modifier.fillMaxWidth(),
        )
        if (query.isNotBlank()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(p.surface)
                    .border(1.dp, p.border, RoundedCornerShape(14.dp))
                    .heightIn(max = 240.dp),
            ) {
                if (results.isEmpty()) item {
                    Text(
                        "没有匹配的歌曲",
                        color = p.text2,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(14.dp),
                    )
                }
                items(results, key = { it.index }) { song ->
                    Text(
                        text = song.name,
                        color = p.text,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                AppController.playSongAt(song.index, autoplay = true)
                                AppController.searchQuery = ""
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

// --------------------------------------------------------------------- 进度

@Composable
private fun ProgressBlock() {
    val p = LocalPalette.current
    val song = PlayerController.currentSong
    key(song?.url) {
        val duration = PlayerController.durationSec
        var drag by remember { mutableStateOf<Float?>(null) }
        val fraction = drag ?: if (duration > 0) (PlayerController.positionSec / duration).toFloat() else 0f
        Slider(
            value = fraction.coerceIn(0f, 1f),
            enabled = duration > 0 && PlayerController.isPrepared,
            onValueChange = { drag = it },
            onValueChangeFinished = {
                drag?.let {
                    PlayerController.seekTo(it * duration)
                    AppController.onUserTransportAction()
                }
                drag = null
            },
            colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent, inactiveTrackColor = p.border),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "播放进度" },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(LrcParser.formatTime(drag?.let { it * duration } ?: PlayerController.positionSec),
                color = p.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            if (PlayerController.isBuffering || (PlayerController.playIntent && !PlayerController.isPrepared)) {
                Text("正在缓冲", color = p.accent, fontSize = 12.sp)
            }
            Text(LrcParser.formatTime(duration), color = p.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

// --------------------------------------------------------------------- 倍速

@Composable
private fun SpeedBlock() {
    val p = LocalPalette.current
    val rate = PlayerController.rate
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("播放速度")
            Text(
                text = "${trimRate(rate)}x",
                color = p.accent2,
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Slider(
            value = rate,
            onValueChange = {
                PlayerController.updateRate(it)
                AppController.onUserTransportAction()
            },
            valueRange = 0.5f..2f,
            steps = 29,
            modifier = Modifier.semantics { contentDescription = "播放速度" },
            colors = SliderDefaults.colors(
                thumbColor = p.accent2,
                activeTrackColor = p.accent2,
                inactiveTrackColor = p.border,
            ),
        )
    }
}

private fun trimRate(rate: Float): String {
    val rounded = Math.round(rate * 100) / 100f
    return if (rounded == rounded.toInt().toFloat()) rounded.toInt().toString()
    else String.format(java.util.Locale.US, "%.2f", rounded).trimEnd('0').trimEnd('.')
}

// --------------------------------------------------------------------- 歌单

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistBlock() {
    val p = LocalPalette.current
    var expanded by remember { mutableStateOf(false) }
    val selected = AppController.playlists.firstOrNull { it.id == AppController.selectedPlaylistId }
    val label = selected?.name ?: AppController.selectedPlaylistId ?: "未选择"

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel("选择歌单")
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.surface2)
                    .border(1.dp, p.border, RoundedCornerShape(10.dp))
                    .clickable { expanded = true }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$label（${PlayerController.songs.size} 首）",
                    color = p.text,
                    fontSize = 14.sp,
                    modifier = Modifier.weight(1f),
                )
                Text("▾", color = p.text2, fontSize = 13.sp)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                AppController.playlists.forEach { playlist ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                "${playlist.name}（${if (playlist.id == AppController.selectedPlaylistId) PlayerController.songs.size else playlist.displayCount} 首）",
                                color = if (playlist.id == AppController.selectedPlaylistId) p.accent else p.text,
                                fontSize = 14.sp,
                            )
                        },
                        onClick = {
                            expanded = false
                            AppController.selectPlaylist(playlist.id)
                        },
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PillButton(
                text = if (AppController.scanning) "扫描中…" else "重新扫描歌单",
                onClick = { if (!AppController.scanning) AppController.rescan() },
            )
            PillButton(
                text = "后台保活设置",
                onClick = { AppController.openBatteryOptimizationSettings() },
            )
            PillButton(
                text = "播放诊断日志",
                onClick = { AppController.diagSheetOpen = true },
            )
            if (AppController.scanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = p.accent,
                    strokeWidth = 2.dp,
                )
            }
        }
        if (AppController.scanHint.isNotBlank()) {
            Text(AppController.scanHint, color = p.text2, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

// --------------------------------------------------------------------- 视频

@Composable
private fun VideoBlock() {
    val p = LocalPalette.current
    var failed by remember { mutableStateOf(false) }
    // 点播才加载：VideoView 一 setVideoURI 就会去缓冲整个 mp4（8MB），
    // 从后台回到前台时 Compose 重建视图会顺手把视频也拉一遍，把音频流饿死
    // ——这正是“回到前台音乐就停”的嫌疑之一，所以改成用户点了才加载。
    var activated by remember { mutableStateOf(false) }
    val url = Config.BASE_URL + Config.VIDEO_PATH

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel("视频")
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .border(1.dp, p.border, RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            when {
                failed -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("视频加载失败", color = Color.White, fontSize = 14.sp)
                    PillButton("重新加载", onClick = { failed = false })
                }

                !activated -> PillButton(
                    text = "▶ 播放视频",
                    onClick = { activated = true },
                )

                else -> AndroidView(
                    onRelease = { it.stopPlayback() },
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setOnErrorListener { _, _, _ ->
                                failed = true
                                true
                            }
                            setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                            setVideoURI(Uri.parse(url))
                            start()
                        }
                    },
                )
            }
        }
    }
}
