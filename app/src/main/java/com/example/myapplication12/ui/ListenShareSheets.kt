package com.example.myapplication12.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.AppController
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.example.myapplication12.media.PlayerController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.example.myapplication12.net.ListenTogether

@Composable
fun ListenSheet() {
    val lt = ListenTogether
    val p = LocalPalette.current
    val close = { AppController.listenSheetOpen = false }
    var user by rememberSaveable { mutableStateOf(lt.userId) }
    var room by rememberSaveable { mutableStateOf(AppController.pendingRoomCode.orEmpty()) }
    val code = remember(room, AppController.serverAddress) { AppController.invitationCode(room) }
    val invitationHint = when {
        room.isBlank() || code != null -> null
        room.contains("://") -> "链接无效或来自其他服务器。请核对邀请地址和「播放设置」中的服务后台。"
        else -> "请填写房间码或完整的邀请链接。"
    }
    var details by rememberSaveable(lt.roomId) { mutableStateOf(false) }
    val joined = lt.roomId != null
    val showChat = joined && lt.modern && !details
    DisposableEffect(showChat) {
        lt.setViewingChat(showChat)
        onDispose { lt.setViewingChat(false) }
    }

    BottomSheet(onDismiss = close, modifier = Modifier.heightIn(max = 680.dp)) {
        SheetHeader("一起听", close, if (joined) "${lt.users.size} 人" else null)
        if (!joined) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp, 0.dp, 18.dp, 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SectionLabel("房间昵称")
                PillTextField(user, { user = it.take(20) }, "留空自动生成", Modifier.fillMaxWidth())
                PillButton("创建房间", { AppController.createRoom(user) }, Modifier.fillMaxWidth(),
                    primary = true, enabled = !lt.connecting)
                DividerLabel("或通过房间码加入")
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillTextField(room, { input ->
                        val value = input.trim()
                        room = if (value.contains("://")) AppController.invitationCode(value) ?: value
                            else value.uppercase()
                    }, "房间码或邀请链接", Modifier.weight(1f), onSubmit = {
                        if (!lt.connecting && code != null) AppController.joinRoom(code, user)
                    })
                    PillButton("加入", { code?.let { AppController.joinRoom(it, user) } },
                        enabled = !lt.connecting && code != null)
                }
                if (invitationHint != null) {
                    Text(invitationHint, color = p.accent2, fontSize = 13.sp, lineHeight = 20.sp)
                } else if (lt.connecting) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在进入房间…", color = p.text2, fontSize = 13.sp)
                    }
                } else {
                    Text(lt.lastError ?: "成员可以共同切歌、暂停、调整进度和倍速。房间聊天仅在房间有效期内保留。",
                        color = if (lt.lastError == null) p.text2 else p.accent2, fontSize = 13.sp, lineHeight = 20.sp)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(lt.roomId.orEmpty(), fontSize = 19.sp, color = p.accent,
                            fontFamily = FontFamily.Monospace, letterSpacing = 2.sp, fontWeight = FontWeight.Bold)
                        val status = when {
                            !lt.connected -> "断线重连中"
                            !lt.modern -> "兼容模式"
                            lt.latency < 1 -> "正在校时"
                            else -> "已连接 · ${lt.latency} ms"
                        }
                        Text(status, color = if (lt.connected) p.text2 else p.accent2, fontSize = 12.sp)
                    }
                    PillButton("邀请", { AppController.copyToClipboard(AppController.buildInviteLink(), "邀请链接已复制") })
                    if (lt.modern) PillButton(if (details) "聊天" + if (lt.unread > 0) " ${lt.unread}" else "" else "成员",
                        { details = !details }, active = details)
                }
                if (showChat) RoomChat() else RoomMembers()
            }
        }
    }
}

@Composable
private fun RoomChat() {
    val p = LocalPalette.current
    val lt = ListenTogether
    val messages = lt.messages
    var draft by rememberSaveable(lt.roomId) { mutableStateOf("") }
    val send = { if (lt.sendChat(draft)) draft = "" }
    val scroll = rememberLazyListState()
    val format = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    LaunchedEffect(messages.lastOrNull()) {
        if (messages.isNotEmpty() && (scroll.firstVisibleItemIndex <= 1 || messages.last().user == lt.userId)) {
            scroll.scrollToItem(0)
        }
    }
    Column(Modifier.fillMaxWidth().height(434.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.surface2).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(PlayerController.currentSong?.name ?: "还没有播放歌曲", color = p.text, maxLines = 1,
                overflow = TextOverflow.Ellipsis, fontSize = 14.sp, modifier = Modifier.weight(1f))
            PillButton(if (PlayerController.canPause) "暂停" else "播放", {
                PlayerController.togglePlay()
                AppController.onUserTransportAction()
            }, enabled = PlayerController.currentSong != null)
        }
        if (messages.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("聊聊正在听的这首歌吧", color = p.text2, fontSize = 14.sp)
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                items(messages.asReversed(), key = { "${it.user}:${it.clientId}" }) { item ->
                    val own = item.user == lt.userId
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (own) Alignment.End else Alignment.Start) {
                        val status = when {
                            item.failed -> "未送达"
                            item.id == 0L -> "等待发送"
                            else -> format.format(Date(item.sentAt))
                        }
                        Text("${if (own) "我" else item.user}  ·  $status", color = p.text2, fontSize = 11.sp)
                        Text(item.text, color = if (own) p.onAccent else p.text, fontSize = 15.sp, lineHeight = 21.sp,
                            modifier = Modifier.widthIn(max = 282.dp).clip(RoundedCornerShape(15.dp))
                                .background(if (own) p.accent else p.surface2).padding(12.dp, 8.dp))
                        if (item.failed) PillButton("重新发送", { lt.retryChat(item) })
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillTextField(draft, { draft = it.take(300) }, if (lt.connected) "发消息" else "重连后自动发送",
                Modifier.weight(1f), action = ImeAction.Send, onSubmit = send)
            PillButton("发送", send, primary = true, enabled = draft.isNotBlank())
        }
    }
}

@Composable
private fun RoomMembers() {
    val p = LocalPalette.current
    val lt = ListenTogether
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!lt.modern) Text("服务器升级后可使用房间聊天。", color = p.accent2, fontSize = 13.sp)
        if (!lt.connected) PillButton("立即重连", lt::retry, enabled = !lt.connecting)
        lt.users.forEach { user ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.surface2).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(user.id, color = p.text, modifier = Modifier.weight(1f))
                if (user.id == lt.userId) Tag("我", p.accent2)
                if (user.isHost) Tag("房主", p.accent)
                if (user.id == lt.controller) Tag("同步来源", p.accent)
            }
        }
        PillButton("同步我的播放进度", { AppController.onUserTransportAction() }, Modifier.fillMaxWidth(),
            enabled = lt.connected && PlayerController.hasPlayer)
        PillButton("离开房间", AppController::leaveRoom, Modifier.fillMaxWidth())
    }
}

/** 网页里的 #shareModal：分享链接（歌单 / 歌曲 / 进度 / 倍速） */
@Composable
fun ShareSheet() {
    val p = LocalPalette.current
    BottomSheet(
        onDismiss = { AppController.shareSheetOpen = false },
        modifier = Modifier.heightIn(max = 520.dp),
    ) {
        SheetHeader(title = "分享歌曲", onClose = { AppController.shareSheetOpen = false })
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionLabel("专属链接（含歌单 / 歌曲 / 进度）")
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(50))
                    .background(p.surface2)
                    .border(1.dp, p.border, RoundedCornerShape(50))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Text(
                    text = AppController.shareLink,
                    color = p.text,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(
                    text = "复制链接",
                    primary = true,
                    onClick = { AppController.copyToClipboard(AppController.shareLink, "链接已复制") },
                    modifier = Modifier.weight(1f),
                )
                PillButton(
                    text = "打开链接",
                    onClick = { AppController.openInBrowser(AppController.shareLink) },
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = "打开链接会自动切换到对应歌单，并直接播放该歌曲、跳到对应进度。链接由前端生成，无需后端额外接口。",
                color = p.text2,
                fontSize = 12.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.Normal,
            )
        }
    }
}
