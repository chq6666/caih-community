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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.AppController

/**
 * 播放诊断日志面板。
 *
 * 用途：像“后台/锁屏回来后音乐停止”这种在别人机器上才能复现的问题，
 * 光看代码路径判断不了，必须看现场。这里能看到最近发生的事件：
 * Activity 生命周期、前台服务启停、音频焦点变化、播放器 prepare/error/completion、
 * 卡死自愈与每一次 pause 的来源。复现一次之后把内容发出来即可定位。
 */
@Composable
fun DiagSheet(onDismiss: () -> Unit) {
    val p = LocalPalette.current
    var refreshTick by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    val logText = remember(refreshTick) { AppController.diagText() }

    BottomSheet(onDismiss = onDismiss, modifier = Modifier.heightIn(max = 640.dp)) {
        SheetHeader(title = "播放诊断日志", onClose = onDismiss)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = AppController.diagPath(),
                color = p.text2,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(p.surface2)
                    .border(1.dp, p.border, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    text = logText.ifBlank { "（暂无日志）" },
                    color = p.text,
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(
                    text = "刷新",
                    onClick = { refreshTick++ },
                )
                PillButton(
                    text = if (copied) "已复制 ✓" else "复制全部",
                    primary = true,
                    onClick = {
                        AppController.copyToClipboard(AppController.diagText(), "日志已复制")
                        copied = true
                    },
                    modifier = Modifier.weight(1f),
                )
                PillButton(
                    text = "清空",
                    onClick = {
                        AppController.clearDiag()
                        refreshTick++
                    },
                )
            }
            Text(
                text = "复现一次“音乐自己停了”之后，把这里的内容复制发我，就能确定是谁按下了暂停。",
                color = p.text2,
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
        }
    }
}
