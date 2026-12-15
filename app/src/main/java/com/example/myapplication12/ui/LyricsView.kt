package com.example.myapplication12.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.myapplication12.core.LyricsLine
import com.example.myapplication12.media.LrcParser
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 歌词窗（第三版渲染实现）。
 *
 * 前两版的问题：
 *  1. 整条歌词轨放在一个超高 Column 里（几百行 = 几千 dp），再靠 `requiredHeight` + 整体
 *     `translationY` 平移，还要叠一层 `BlendMode.DstIn` 渐变遮罩和每行一个 alpha 图层。
 *     这类“超大布局节点 + 离屏合成 + 几十个图层”的写法在部分 GPU/ROM 上会渲染错位，
 *     表现就是歌词看起来“乱”。
 *  2. 位移用动画、高亮却瞬间切换，动画期间“中间那句”和“亮的那句”不是同一句。
 *
 * 现在改成最朴素的方案：**只渲染视口附近的 7 行**，每行用 `Modifier.offset` 放在
 * 由同一个动画索引算出的位置上，透明度按“离中心多远”直接算出来。
 * 没有超大节点、没有遮罩混合、没有逐行动画 —— 中间那行永远就是高亮那行。
 *
 * [offsetSec] 是用户可调的歌词偏移（正数=歌词提前显示）。
 */
@Composable
fun LyricsView(
    lines: List<LyricsLine>,
    positionSec: Double,
    modifier: Modifier = Modifier,
    offsetSec: Float = 0f,
    rows: Int = 3,
    lineHeight: Dp = 72.dp,
) {
    if (lines.isEmpty()) return
    val p = LocalPalette.current
    val density = LocalDensity.current
    val lineHeightPx = with(density) { lineHeight.toPx() }

    // 还没唱到第一句时不高亮任何行（前奏/间奏）
    val targetIndex = LrcParser.activeIndexOrNone(lines, positionSec + offsetSec)
    val animTarget = if (targetIndex < 0) 0 else targetIndex

    val animIndex = remember(lines) { Animatable(animTarget.toFloat()) }
    LaunchedEffect(animTarget, lines) {
        val current = animIndex.value
        val jump = abs(animTarget - current)
        // 换歌、拖进度这类大跳直接对齐；只有相邻行才滑动，避免“飞速掠过一屏”的观感
        if (jump > 3f) {
            animIndex.snapTo(animTarget.toFloat())
        } else {
            animIndex.animateTo(
                targetValue = animTarget.toFloat(),
                animationSpec = tween(
                    durationMillis = 300,
                    easing = CubicBezierEasing(0.4f, 0f, 0.2f, 1f),
                ),
            )
        }
    }

    val center = animIndex.value
    val baseRow = floor(center).toInt()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(lineHeight * rows)
            .clip(RoundedCornerShape(10.dp))
            .background(p.surface2)
            .border(1.dp, p.border, RoundedCornerShape(10.dp))
            .clipToBounds(),
    ) {
        // 只画视口上下各 rows 行，足够了
        for (i in (baseRow - rows)..(baseRow + rows)) {
            if (i !in lines.indices) continue
            val distance = abs(i - center)
            // 中间那行（距离 < 0.5）就是高亮行；越远越淡，等效于原来的渐变遮罩
            val active = targetIndex >= 0 && distance < 0.5f
            val alpha = if (targetIndex < 0) 0.60f
                else 1f - distance.coerceAtMost(1.5f) / 1.5f * 0.78f
            val y = ((i - center + (rows - 1) / 2f) * lineHeightPx).roundToInt()
            LyricRow(
                line = lines[i],
                active = active,
                alpha = alpha,
                height = lineHeight,
                modifier = Modifier.offset { IntOffset(0, y) },
            )
        }
    }
}

@Composable
private fun LyricRow(
    line: LyricsLine,
    active: Boolean,
    alpha: Float,
    height: Dp,
    modifier: Modifier = Modifier,
) {
    val p = LocalPalette.current
    Column(
        modifier = modifier
            .height(height)
            .fillMaxWidth()
            .graphicsLayer { this.alpha = alpha }
            .padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = line.en,
            color = if (active) p.accent else p.text,
            fontSize = 14.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            lineHeight = 19.sp,
        )
        if (line.zh.isNotBlank()) {
            Text(
                text = line.zh,
                color = if (active) p.text else p.text2,
                fontSize = 11.5.sp,
                textAlign = TextAlign.Center,
                lineHeight = 15.sp,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}
