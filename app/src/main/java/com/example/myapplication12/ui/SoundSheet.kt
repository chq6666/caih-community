package com.example.myapplication12.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import com.example.myapplication12.media.SoundDesign
import com.example.myapplication12.media.ToneSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.media.ListeningEffects
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.media.SoundMode
import kotlin.math.roundToInt

@Composable
fun SoundSheet(onClose: () -> Unit) {
    val p = LocalPalette.current
    val fx = ListeningEffects
    val selected = fx.mode
    var showTools by remember { mutableStateOf(!selected.creative && selected != SoundMode.ORIGINAL) }
    BottomSheet(onDismiss = onClose, modifier = Modifier.heightIn(max = 740.dp)) {
        SheetHeader("音乐音效", onClose)
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 18.dp, end = 18.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton("听感风格", { showTools = false }, Modifier.weight(1f), active = !showTools)
                PillButton("音频校正", { showTools = true }, Modifier.weight(1f), active = showTools)
            }
            if (!showTools) {
                SoundMode.entries.filter { it.creative }.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { mode ->
                            PillButton(mode.title, { fx.choose(mode) }, Modifier.weight(1f), primary = mode == selected)
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.surface2).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(selected.title, color = p.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(fx.status, color = p.text2, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (selected != SoundMode.ORIGINAL) PillButton(
                        text = if (fx.bypassed) "恢复音效" else "对照原声",
                        active = fx.bypassed, onClick = fx::compare,
                    )
                }
                if (!showTools && selected.creative) {
                    Text(selected.description, color = p.text2, fontSize = 13.sp)
                    ToneEditor(selected)
                } else if (!showTools) {
                    Text("选择一种风格试听，或在同一进度对照原声。", color = p.text2, fontSize = 13.sp)
                }
                if (showTools && selected.adjustable) ThresholdControl(selected)
                if (showTools && selected == SoundMode.QUIET) {
                    val v = fx.volume
                    Text("比参考音量低 20 dB 时，低频和高频相对中频分别补偿 5 dB 和 2 dB。", color = p.text2, fontSize = 13.sp)
                    if (v != null && !fx.bypassed) {
                        Text("媒体音量 ${v.index}/${v.max} · 此类输出参考档 ${v.reference}",
                            color = p.text, fontSize = 13.sp)
                        if (v.index > 0) PillButton("用当前音量作参考", onClick = fx::calibrate)
                    }
                }
            }
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SoundMode.entries.filter {
                    it == SoundMode.ORIGINAL || (showTools && !it.creative && it != SoundMode.CLASSIC) ||
                        (!showTools && it == SoundMode.CLASSIC)
                }.forEach { mode ->
                    val supported = !mode.advanced || Build.VERSION.SDK_INT >= 28
                    val hasTrack = mode != SoundMode.CD || PlayerController.currentSong != null
                    val enabled = supported && hasTrack
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .selectable(selected = mode == selected, enabled = enabled,
                                role = Role.RadioButton, onClick = { fx.choose(mode) })
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = mode == selected, enabled = enabled, onClick = null)
                        Column {
                            Text(mode.title, fontWeight = FontWeight.Medium, color = if (enabled) p.text else p.text2)
                            val detail = when {
                                !supported -> "需要 Android 9 或更新版本"
                                !hasTrack -> "选择一首带 PRE 标记的抓轨后启用"
                                else -> mode.description
                            }
                            Text(detail, fontSize = 13.sp, lineHeight = 18.sp, color = p.text2)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThresholdControl(mode: SoundMode) {
    val fx = ListeningEffects
    val p = LocalPalette.current
    var value by remember(mode, fx.threshold) { mutableIntStateOf(fx.threshold) }
    Text("触发阈值  $value dB", color = p.text, fontSize = 14.sp)
    Slider(
        value = value.toFloat(), onValueChange = { value = it.roundToInt() },
        onValueChangeFinished = { fx.changeThreshold(value) },
        valueRange = mode.thresholdRange.first.toFloat()..mode.thresholdRange.last.toFloat(),
        steps = mode.thresholdRange.last - mode.thresholdRange.first - 1,
        modifier = Modifier.semantics { contentDescription = "触发阈值" },
    )
    Text("阈值越低，越轻的声音也会触发处理。", color = p.text2, fontSize = 12.sp)
}

@Composable
private fun ToneEditor(selected: SoundMode) {
    val p = LocalPalette.current
    val fx = ListeningEffects
    val tone = fx.tone
    val shape = SoundDesign.contour(selected, tone)
    Canvas(Modifier.fillMaxWidth().height(68.dp).semantics { contentDescription = "低频到高频的相对增益曲线" }) {
        val baseline = size.height * 0.56f
        val step = size.width / (shape.size - 1)
        drawLine(p.border, Offset(0f, baseline), Offset(size.width, baseline), 1.dp.toPx())
        val curve = Path()
        shape.forEachIndexed { i, band ->
            val x = step * i
            val y = baseline - band.gainDb * size.height / 16f
            if (i == 0) curve.moveTo(x, y) else curve.lineTo(x, y)
            drawCircle(p.accent, 2.5.dp.toPx(), Offset(x, y))
        }
        drawPath(curve, p.accent, style = Stroke(2.dp.toPx()))
        curve.lineTo(size.width, size.height)
        curve.lineTo(0f, size.height)
        curve.close()
        drawPath(curve, Brush.verticalGradient(listOf(p.accent.copy(alpha = .25f), p.accent.copy(alpha = 0f))))
    }
    ToneSlider("强度", tone.intensity, 0..100, 5) { fx.changeTone(tone.copy(intensity = it)) }
    ToneSlider("低音", tone.bass) { fx.changeTone(tone.copy(bass = it)) }
    ToneSlider("人声", tone.vocal) { fx.changeTone(tone.copy(vocal = it)) }
    ToneSlider("高音", tone.treble) { fx.changeTone(tone.copy(treble = it)) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("仅影响本机，按风格保存", fontSize = 12.sp, color = p.text2, modifier = Modifier.weight(1f))
        PillButton("重置风格", { fx.changeTone(ToneSettings()) })
    }
}

@Composable
private fun ToneSlider(label: String, value: Int, range: IntRange = -4..4, step: Int = 1, change: (Int) -> Unit) {
    val p = LocalPalette.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, color = p.text, modifier = Modifier.width(42.dp))
        Slider(value = value.toFloat(), onValueChange = {
            val next = (it / step).roundToInt() * step
            if (value != next) change(next)
        }, valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first) / step - 1,
            modifier = Modifier.weight(1f).semantics { contentDescription = label })
        Text(if (step > 1) "$value%" else (if (value > 0) "+" else "") + "$value dB",
            fontSize = 12.sp, color = p.accent, modifier = Modifier.width(50.dp))
    }
}
