package com.example.myapplication12.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.MainThread
import com.example.myapplication12.core.ServerAddress
import com.example.myapplication12.core.Worker
import com.example.myapplication12.net.ServerApi

@Composable
internal fun ServerSettingsRow() {
    val p = LocalPalette.current
    val current = AppController.serverAddress
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SectionLabel(if (current == Config.defaultServer) "服务后台 · 默认" else "服务后台 · 自定义")
            Text(current, color = p.text, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        PillButton("更换服务器", onClick = { AppController.serverSheetOpen = true }, active = true)
    }
}

@Composable
internal fun ServerSetup() {
    val p = LocalPalette.current
    Box(Modifier.fillMaxSize().background(p.bg).systemBarsPadding().imePadding()
        .verticalScroll(rememberScrollState()).padding(20.dp), contentAlignment = Alignment.Center) {
        Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth(), shape = RoundedCornerShape(26.dp),
            color = p.surface, border = BorderStroke(1.dp, p.border)) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    RecordMark(Modifier.size(58.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("caih 音乐 · 自托管版", color = p.accent, fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold)
                        Text("连接你的音乐库", fontSize = 23.sp, color = p.text, fontWeight = FontWeight.Bold)
                    }
                }
                Text("此版本不内置服务器。填写你的播放器地址，即可播放、在线添加和一起听。",
                    color = p.text2, fontSize = 14.sp, lineHeight = 22.sp)
                ServerForm(firstRun = true)
                CacheSettings(clearOnly = true)
            }
        }
    }
}

@Composable
internal fun ServerSheet() {
    val close = { AppController.serverSheetOpen = false }
    BottomSheet(onDismiss = close) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            SheetHeader("服务后台", onClose = close)
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ServerForm(firstRun = false)
            }
        }
    }
}

@Composable
private fun ServerForm(firstRun: Boolean) {
    val p = LocalPalette.current
    val current = AppController.serverAddress
    val preset = Config.defaultServer
    var input by rememberSaveable(current) { mutableStateOf(current) }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    var ticket by remember { mutableIntStateOf(0) }
    var clearRequested by rememberSaveable { mutableStateOf(false) }
    val parsed = remember(input) { ServerAddress.parse(input) }
    fun edit(text: String) {
        input = text
        ++ticket
        checking = false
        result = ""
        clearRequested = false
    }
    fun test() {
        if (parsed == null || checking) return
        val request = ++ticket
        checking = true
        result = "正在检查歌单接口…"
        Worker.run {
            val message = runCatching { ServerApi.probe(parsed) }.getOrDefault("暂时无法连接，请检查地址。")
            MainThread.post {
                if (request == ticket) {
                    result = message
                    checking = false
                }
            }
        }
    }
    SectionLabel("服务器地址")
    PillTextField(input, { edit(it) }, "https://你的域名 或 主机:端口", Modifier.fillMaxWidth(),
        keyboardType = KeyboardType.Uri, onSubmit = { test() })
    val hint = when {
        input.isNotBlank() && parsed == null -> "请填写有效的 HTTP 或 HTTPS 地址，不能包含账号、参数或片段。"
        result.isNotEmpty() -> result
        parsed != null && parsed != input.trim() -> "将连接到 $parsed"
        parsed?.startsWith("http://") == true -> "当前使用明文 HTTP。请只连接可信的服务器。"
        else -> "使用播放器首页地址。支持主机和端口，公网建议使用 HTTPS。"
    }
    Text(hint, color = when {
        result.startsWith("连接成功") -> p.accent
        (input.isNotBlank() && parsed == null) || (!checking && result.isNotBlank()) -> p.accent2
        else -> p.text2
    },
        fontSize = 13.sp, lineHeight = 19.sp)
    if (!firstRun) {
        Text("切换会停止播放并退出房间。原服务器上的云端任务继续运行，切回后可查看进度。",
            fontSize = 13.sp, lineHeight = 20.sp, color = p.text2)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(if (checking) "测试中…" else "测试连接", { test() }, Modifier.weight(1f),
            enabled = !checking && parsed != null)
        PillButton(if (firstRun) "保存并进入" else "保存并切换",
            { parsed?.let { AppController.switchServer(it) } }, Modifier.weight(1.25f),
            primary = true, bold = true, enabled = parsed != null && parsed != current)
    }
    if (!firstRun && preset.isNotBlank()) {
        if (current != preset) {
            PillButton("恢复默认", { AppController.switchServer(preset) }, Modifier.fillMaxWidth())
            Text("默认地址  $preset", color = p.text2, fontSize = 12.sp)
        } else if (input != preset) {
            PillButton("恢复默认", { edit(preset) }, Modifier.fillMaxWidth())
        } else {
            Text("当前使用默认服务器", color = p.accent, fontSize = 13.sp)
        }
    } else if (!firstRun) {
        if (clearRequested) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("取消", { clearRequested = false }, Modifier.weight(1f))
                PillButton("确认清除地址", { AppController.switchServer("") }, Modifier.weight(1.25f), active = true)
            }
        } else {
            PillButton("清除地址并退出", { clearRequested = true }, Modifier.fillMaxWidth())
        }
    }
}
