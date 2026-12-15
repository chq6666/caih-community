package com.example.myapplication12.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.MainThread
import com.example.myapplication12.core.Song
import com.example.myapplication12.core.Worker
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.net.CloudMusicApi
import com.example.myapplication12.net.OnlineLyrics
import java.util.concurrent.atomic.AtomicInteger

@Composable
internal fun LyricSearchDialog(song: Song, onDismiss: () -> Unit, onChosen: (String) -> Unit) {
    val session = Config.session
    key(session, song.src, song.urlQuery) {
        val p = LocalPalette.current
        var query by remember { mutableStateOf(song.baseName.replace(" - ", " ").trim().take(100)) }
        var results by remember { mutableStateOf(emptyList<CloudMusicApi.Track>()) }
        var searching by remember { mutableStateOf(false) }
        var fetching by remember { mutableStateOf<Long?>(null) }
        var message by remember { mutableStateOf<String?>(null) }
        val choose by rememberUpdatedState(onChosen)
        val ticket = remember { AtomicInteger() }
        DisposableEffect(ticket) {
            onDispose { ticket.incrementAndGet() }
        }
        val close = {
            ticket.incrementAndGet()
            onDismiss()
        }
        // Also check the live player in case a song change precedes recomposition.
        fun current(request: Int = ticket.get()): Boolean {
            val playing = PlayerController.currentSong ?: return false
            return request == ticket.get() && session === Config.session &&
                playing.src == song.src && playing.urlQuery == song.urlQuery
        }
        fun search() {
            val text = query.trim()
            if (text.isEmpty() || searching || fetching != null || !current()) return
            val request = ticket.incrementAndGet()
            searching = true
            message = null
            results = emptyList()
            Worker.run {
                if (request != ticket.get()) return@run
                val response = runCatching {
                    val catalog = CloudMusicApi.sources()
                    val sources = catalog.sources.filter { it.catalog == "wy" }
                    val source = sources.firstOrNull { it.id == catalog.defaultId } ?: sources.firstOrNull()
                        ?: throw CloudMusicApi.Rejected("当前服务器未提供网易云曲库")
                    if (request != ticket.get()) return@run
                    CloudMusicApi.search(text, source.id)
                }
                MainThread.post {
                    if (!current(request)) return@post
                    searching = false
                    results = response.getOrDefault(emptyList())
                    val error = response.exceptionOrNull()
                    message = when {
                        error is CloudMusicApi.Rejected -> error.message ?: "当前曲库暂不可用"
                        error != null -> "搜索失败，请检查网络后重试"
                        results.isEmpty() -> "没有找到歌曲，试试只输入歌名或歌手"
                        else -> null
                    }
                }
            }
        }
        fun fetch(track: CloudMusicApi.Track) {
            if (searching || fetching != null || track !in results || !current()) return
            val request = ticket.incrementAndGet()
            fetching = track.id
            message = null
            Worker.run {
                if (request != ticket.get()) return@run
                val response = runCatching { OnlineLyrics.fetch(track.id) }
                MainThread.post {
                    if (!current(request)) return@post
                    fetching = null
                    val text = response.getOrNull()
                    when {
                        response.isFailure -> message = "获取歌词失败，请重试或选择其他版本"
                        text.isNullOrBlank() -> message = "这个版本暂无歌词，请选择其他版本"
                        else -> choose(text)
                    }
                }
            }
        }

        BottomSheet(onDismiss = close) {
            val focus = LocalFocusManager.current
            val submit = {
                focus.clearFocus()
                search()
            }
            SheetHeader("找歌词", onClose = close)
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("搜索会通过当前服务器查询网易云曲库，选择歌曲后按歌曲编号获取歌词。",
                    color = p.text2, fontSize = 13.sp, lineHeight = 19.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillTextField(query, { value ->
                        ticket.incrementAndGet()
                        query = value.take(100)
                        searching = false
                        fetching = null
                        results = emptyList()
                        message = null
                    }, "输入歌名或歌手", Modifier.weight(1f), action = ImeAction.Search, onSubmit = submit)
                    PillButton(if (searching) "搜索中…" else "搜索", onClick = submit, primary = true,
                        enabled = query.isNotBlank() && !searching && fetching == null)
                }
                message?.let { Text(it, color = p.accent2, fontSize = 13.sp) }
                if (results.isNotEmpty()) {
                    SectionLabel("选择与当前歌曲匹配的版本")
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)
                        .clip(RoundedCornerShape(16.dp)).background(p.surface2)) {
                        items(results) { track ->
                            Row(Modifier.fillMaxWidth()
                                .clickable(enabled = fetching == null, role = Role.Button) { fetch(track) }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(track.name, color = p.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(listOf(track.artists, track.album).filter { it.isNotBlank() }.joinToString(" · "),
                                        color = p.text2, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                Text(if (fetching == track.id) "获取中…" else "选用",
                                    color = if (fetching == null || fetching == track.id) p.accent else p.text2,
                                    fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}
