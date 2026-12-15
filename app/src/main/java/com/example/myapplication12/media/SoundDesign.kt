package com.example.myapplication12.media

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sqrt

enum class SoundMode(val title: String, val description: String) {
    ORIGINAL("原声", "直接播放录音。"),
    POP("鲜活流行", "鼓点更有弹性，主唱靠前，保留高频亮度。"),
    VOCAL("贴耳人声", "突出咬字和呼吸，收起容易盖过歌声的低中频。"),
    PUNCH("深潜节拍", "加强底鼓和贝斯的下潜，让节奏更有分量。"),
    AIR("清透器乐", "拉开弦乐与镲片的明暗层次，保留木吉他的温暖。"),
    DE_ESS("齿音控制", "人声的「丝」「嘶」特别突出时使用。只压低 4.8–10 kHz 中超过阈值的部分。"),
    BASS("低频收束", "低音鼓或贝斯偶尔轰头时使用。只控制 160 Hz 以下的强音，保留轻奏和人声。"),
    QUIET("小音量补偿", "随媒体音量恢复低频和高频的相对存在感。可把日常听音音量设为参考。"),
    CD("CD 去预加重", "仅用于标有 PRE 且尚未校正的 CD 抓轨。按 50/15 μs 曲线衰减高频，仅记住这首歌。"),
    CLASSIC("经典增强", "原版的均衡、低音与响度增强，依设备效果器而定。");

    val creative: Boolean get() = this == POP || this == VOCAL || this == PUNCH || this == AIR
    val advanced: Boolean get() = this != ORIGINAL && this != CLASSIC
    val adjustable: Boolean get() = this == DE_ESS || this == BASS
    val defaultThreshold: Int get() = if (this == BASS) -16 else -24
    val thresholdRange: IntRange get() = if (this == BASS) -30..-8 else -38..-12
}

data class ToneSettings(val intensity: Int = 75, val bass: Int = 0, val vocal: Int = 0, val treble: Int = 0) {
    fun bounded() = ToneSettings(intensity.coerceIn(0, 100), bass.coerceIn(-4, 4),
        vocal.coerceIn(-4, 4), treble.coerceIn(-4, 4))
}

internal data class GainBand(val upperHz: Float, val gainDb: Float)
internal data class CompressorBand(
    val upperHz: Float, val thresholdDb: Float, val ratio: Float,
    val attackMs: Float, val releaseMs: Float, val kneeDb: Float,
)

// Band edges are upper cutoffs in Android DynamicsProcessing. The channel configuration is
// identical on left and right. All dynamics bands have unity makeup and no expansion.
internal object SoundDesign {
    private const val TOP = 20_000f

    fun compressors(mode: SoundMode, thresholdDb: Int): List<CompressorBand> {
        val threshold = thresholdDb.coerceIn(mode.thresholdRange).toFloat()
        fun pass(edge: Float) = CompressorBand(edge, 0f, 1f, 5f, 100f, 0f)
        return when (mode) {
            SoundMode.DE_ESS -> listOf(pass(4800f),
                CompressorBand(10000f, threshold, 2.5f, 3f, 85f, 4f), pass(TOP))
            SoundMode.BASS -> listOf(CompressorBand(160f, threshold, 2f, 25f, 180f, 6f), pass(TOP))
            else -> emptyList()
        }
    }

    // Relative to the reference fader setting, as in CamillaDSP Loudness with attenuate_mid.
    // Treat a muted (-infinity) stream as maximum drop. No absolute SPL is inferred.
    fun volumeDrop(referenceDb: Float, currentDb: Float): Float =
        (referenceDb - currentDb).coerceIn(0f, 20f)

    // Relative targets, in dB. Adjacent bands overlap in the three user controls so a
    // one-step adjustment cannot create a narrow spike. Preserve headroom at every mix.
    private val edges = listOf(55f, 95f, 160f, 260f, 480f, 900f, 1600f, 2800f, 4600f, 7200f, 11500f, TOP)
    private val profiles = mapOf(
        SoundMode.POP to listOf(3.8f, 4.2f, 2.5f, 0.2f, -1.3f, -0.4f, 1.2f, 2.0f, 1.6f, 0.5f, 2.6f, 3.1f),
        SoundMode.VOCAL to listOf(-1.6f, -1f, -0.4f, 0.6f, -0.7f, 0.5f, 2.4f, 3.6f, 2.1f, -0.6f, 0.7f, 1.6f),
        SoundMode.PUNCH to listOf(5.7f, 6f, 3.8f, 0.8f, -1.5f, -1f, 0f, 1.1f, 0.8f, 0f, 1.8f, 1.4f),
        SoundMode.AIR to listOf(0f, 0.6f, 1.4f, 0.7f, -1f, -1.5f, -0.5f, 0.6f, 1.6f, 1.2f, 3.5f, 4.6f),
    )

    fun contour(mode: SoundMode, settings: ToneSettings): List<GainBand> {
        val base = profiles.getValue(mode)
        val tone = settings.bounded()
        return edges.mapIndexed { i, edge ->
            val bass = when (i) { 0, 1 -> 1f; 2 -> 0.8f; 3 -> 0.45f; 4 -> 0.15f; else -> 0f }
            val voice = when (i) { 4 -> 0.2f; 5 -> 0.6f; 6, 7 -> 1f; 8 -> 0.7f; 9 -> 0.15f; else -> 0f }
            val treble = when (i) { 8 -> 0.15f; 9 -> 0.55f; 10, 11 -> 1f; else -> 0f }
            val relative = base[i] + tone.bass * bass + tone.vocal * voice + tone.treble * treble
            GainBand(edge, relative.coerceIn(-6f, 8f) * tone.intensity / 100f)
        }
    }

    fun equalizer(mode: SoundMode, dropDb: Float = 0f, tone: ToneSettings = ToneSettings()): List<GainBand> = when (mode) {
        SoundMode.POP, SoundMode.VOCAL, SoundMode.PUNCH, SoundMode.AIR -> {
            val shape = contour(mode, tone)
            val peak = shape.maxOf { it.gainDb }.coerceAtLeast(0f)
            shape.map { it.copy(gainDb = it.gainDb - peak) }
        }
        SoundMode.QUIET -> {
            val amount = dropDb.coerceIn(0f, 20f) / 20f
            // Low and high shelves relative to the middle (+5 and +2 dB maximum).
            // Subtract the maximum shelf gain to leave headroom before the system fader.
            val edges = listOf(55f, 90f, 140f, 220f, 350f, 1800f, 2800f, 4000f, 6000f, 9000f, TOP)
            val gains = listOf(0f, -0.5f, -1.8f, -3.4f, -4.5f, -5f, -4.8f, -4.3f, -3.7f, -3.2f, -3f)
            edges.mapIndexed { i, edge -> GainBand(edge, gains[i] * amount) }
        }
        SoundMode.CD -> cdBands
        else -> emptyList()
    }

    // |(1 + jω·15 μs) / (1 + jω·50 μs)|. Sample the magnitude at the geometric
    // midpoint of each band, with an effectively flat first band down to DC.
    private val cdBands: List<GainBand> by lazy {
        var lower = 0.0
        listOf(500, 750, 1000, 1250, 1500, 1800, 2100, 2500, 2900, 3350, 3850, 4400,
            5000, 5650, 6400, 7250, 8250, 9400, 10700, 12300, 14300, 16700, 20000).map { upper ->
            val omega = 2 * PI * if (lower == 0.0) 250.0 else sqrt(lower * upper)
            val zero = omega * 15e-6
            val pole = omega * 50e-6
            lower = upper.toDouble()
            GainBand(upper.toFloat(), (10 * log10((1 + zero * zero) / (1 + pole * pole))).toFloat())
        }
    }
}
