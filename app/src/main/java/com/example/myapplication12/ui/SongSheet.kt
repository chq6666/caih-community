package com.example.myapplication12.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.AppController
import com.example.myapplication12.media.PlaybackCache
import com.example.myapplication12.media.PlayerController

/** 网页里的 #songModal：选择歌曲（含搜索、序号、当前曲目高亮与呼吸圆点） */
@Composable
fun SongSheet() {
    val p = LocalPalette.current
    val songs = PlayerController.songs
    val currentIndex = PlayerController.currentIndex
    val query = AppController.sheetSearchQuery

    val filtered = remember(query, songs) {
        AppController.filteredSongs(query)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) {
        val target = filtered.indexOfFirst { it.index == currentIndex }
        if (target > 0) listState.scrollToItem(target)
    }

    BottomSheet(
        onDismiss = { AppController.songSheetOpen = false },
        modifier = Modifier.heightIn(max = 620.dp),
    ) {
        SheetHeader(
            title = "选择歌曲",
            trailing = "共 ${songs.size} 首",
            onClose = { AppController.songSheetOpen = false },
        )
        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
            PillTextField(
                value = query,
                onValueChange = { AppController.sheetSearchQuery = it },
                placeholder = "在歌单中搜索…",
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (filtered.isEmpty()) {
            Text(
                text = if (songs.isEmpty()) "歌单里还没有歌曲" else "没有匹配的歌曲",
                color = p.text2,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).padding(top = 8.dp),
        ) {
            itemsIndexed(filtered, key = { _, song -> song.index }) { _, song ->
                val playing = song.index == currentIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (playing) p.accent.copy(alpha = 0.10f) else Color.Transparent)
                        .clickable {
                            AppController.playSongAt(song.index, autoplay = true)
                            AppController.songSheetOpen = false
                        }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "${song.index + 1}",
                        color = if (playing) p.playing else p.text2,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(26.dp),
                    )
                    Text(
                        text = song.name,
                        color = if (playing) p.playing else p.text,
                        fontSize = 14.sp,
                        fontWeight = if (playing) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        PlaybackCache.isCached(song) -> Tag("已缓存", p.surface2)
                        PlaybackCache.isPartial(song) -> Tag("已缓存片段", p.surface2)
                        AppController.offlineLibrary -> Tag("需联网", p.surface2)
                    }
                    if (playing && PlayerController.isPlaying) PulsingDot()
                }
            }
        }
    }
}

/** 网页里的 .modal-playing-dot 呼吸动画 */
@Composable
private fun PulsingDot() {
    val p = LocalPalette.current
    val transition = rememberInfiniteTransition(label = "dot")
    val scale by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.7f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "dotScale",
    )
    Box(
        modifier = Modifier
            .size(7.dp)
            .scale(scale)
            .clip(RoundedCornerShape(50))
            .background(p.playing),
    )
}
