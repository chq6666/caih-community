package com.example.myapplication12.media

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.Closeable
import kotlin.math.abs

internal interface SessionEffects : Closeable {
    val running: Boolean
    fun enable(on: Boolean)
    fun update(threshold: Int, dropDb: Float, tone: ToneSettings = ToneSettings())
}

private fun AudioEffect.activate() {
    check(hasControl() && setEnabled(true) == AudioEffect.SUCCESS && enabled) { "效果器未取得控制权" }
}

private fun AudioEffect.dispose() {
    try {
        if (hasControl()) setEnabled(false)
    } finally {
        release()
    }
}

@RequiresApi(Build.VERSION_CODES.P)
internal class AdvancedSession(
    sessionId: Int,
    private val mode: SoundMode,
    threshold: Int,
    dropDb: Float,
    tone: ToneSettings = ToneSettings(),
) : SessionEffects {
    private var gains = SoundDesign.equalizer(mode, dropDb, tone)
    private var bands = SoundDesign.compressors(mode, threshold)
    private val effect: DynamicsProcessing

    init {
        require(sessionId > 0 && mode.advanced)
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 1,
            gains.isNotEmpty(), gains.size, bands.isNotEmpty(), bands.size,
            false, 0, false,
        ).build()
        gains.forEachIndexed { i, band -> config.setPreEqBandAllChannelsTo(i, band.native()) }
        bands.forEachIndexed { i, band -> config.setMbcBandAllChannelsTo(i, band.native()) }
        // Android resizes the template to the session's channel count, duplicating its last channel.
        effect = DynamicsProcessing(0, sessionId, config)
        try {
            verifyConfiguration(gains, bands)
            effect.activate()
        } catch (e: RuntimeException) {
            effect.release()
            throw e
        }
    }

    override val running: Boolean get() = effect.hasControl() && effect.enabled
    override fun enable(on: Boolean) {
        check(effect.hasControl() && effect.setEnabled(on) == AudioEffect.SUCCESS && effect.enabled == on)
    }

    override fun update(threshold: Int, dropDb: Float, tone: ToneSettings) {
        check(effect.hasControl()) { "效果器已失去控制权" }
        val nextGains = SoundDesign.equalizer(mode, dropDb, tone)
        nextGains.forEachIndexed { i, band ->
            if (gains[i] != band) effect.setPreEqBandAllChannelsTo(i, band.native())
        }
        val nextBands = SoundDesign.compressors(mode, threshold)
        nextBands.forEachIndexed { i, band ->
            if (bands[i] != band) effect.setMbcBandAllChannelsTo(i, band.native())
        }
        verifyConfiguration(nextGains, nextBands)
        gains = nextGains
        bands = nextBands
    }

    // Some vendor implementations accept a session but ignore unsupported band settings.
    // Read a characteristic band back before presenting this profile as active.
    private fun verifyConfiguration(eq: List<GainBand>, mbc: List<CompressorBand>) {
        val i = mbc.indexOfFirst { it.ratio > 1f }
        if (i >= 0) {
            val actual = effect.getMbcBandByChannelIndex(0, i)
            val requested = mbc[i]
            check(actual.isEnabled && abs(actual.cutoffFrequency - requested.upperHz) < 1f &&
                abs(actual.ratio - requested.ratio) < 0.05f && abs(actual.threshold - requested.thresholdDb) < 0.1f)
        }
        if (eq.isNotEmpty()) {
            val index = eq.indices.minBy { eq[it].gainDb }
            val actual = effect.getPreEqBandByChannelIndex(0, index)
            check(actual.isEnabled && abs(actual.cutoffFrequency - eq[index].upperHz) < 1f &&
                abs(actual.gain - eq[index].gainDb) < 0.1f)
        }
    }

    private fun GainBand.native() = DynamicsProcessing.EqBand(true, upperHz, gainDb)
    private fun CompressorBand.native() = DynamicsProcessing.MbcBand(
        true, upperHz, attackMs, releaseMs, ratio, thresholdDb, kneeDb,
        -96f, 1f, 0f, 0f,
    )

    override fun close() = effect.dispose()
}

/** Compatibility with the original enhancement on Android 7/8 and devices with basic effects only. */
internal class ClassicSession(sessionId: Int) : SessionEffects {
    private val effects = mutableListOf<AudioEffect>()

    init {
        require(sessionId > 0)
        add({ Equalizer(0, sessionId) }) { eq ->
            val max = eq.bandLevelRange[1].toInt()
            for (i in 0 until eq.numberOfBands) {
                val band = i.toShort()
                val hz = eq.getCenterFreq(band) / 1000
                val scale = when {
                    hz < 250 -> 0.85f
                    hz < 1000 -> 0.30f
                    hz < 4000 -> 0.05f
                    else -> 0.50f
                }
                eq.setBandLevel(band, (max * scale).toInt().toShort())
            }
        }
        add({ BassBoost(0, sessionId) }) { if (it.strengthSupported) it.setStrength(700) }
        add({ LoudnessEnhancer(sessionId) }) { it.setTargetGain(350) }
        check(effects.isNotEmpty()) { "设备未提供可用的经典效果器" }
    }

    private fun <T : AudioEffect> add(create: () -> T, configure: (T) -> Unit) {
        val effect = try { create() } catch (_: RuntimeException) { return }
        try {
            configure(effect)
            effect.activate()
            effects += effect
        } catch (_: RuntimeException) {
            effect.release()
        }
    }

    override val running: Boolean get() = effects.any { it.hasControl() && it.enabled }
    override fun enable(on: Boolean) {
        effects.forEach { check(it.hasControl() && it.setEnabled(on) == AudioEffect.SUCCESS && it.enabled == on) }
    }

    override fun update(threshold: Int, dropDb: Float, tone: ToneSettings) = Unit
    override fun close() {
        effects.forEach { runCatching { it.dispose() } }
        effects.clear()
    }
}

/** Use native band centers when DynamicsProcessing is absent or rejects a profile. */
internal class BasicToneSession(
    sessionId: Int,
    private val mode: SoundMode,
    settings: ToneSettings,
) : SessionEffects {
    private val eq = Equalizer(0, sessionId)
    init {
        try {
            check(eq.numberOfBands >= 3 && eq.hasControl())
            update(0, 0f, settings)
            eq.activate()
        } catch (e: RuntimeException) {
            eq.release()
            throw e
        }
    }

    override fun update(threshold: Int, dropDb: Float, tone: ToneSettings) {
        val bands = SoundDesign.equalizer(mode, tone = tone)
        val range = eq.bandLevelRange
        for (i in 0 until eq.numberOfBands) {
            val index = i.toShort()
            val centerHz = eq.getCenterFreq(index) / 1000f
            val target = bands.firstOrNull { centerHz <= it.upperHz } ?: bands.last()
            val gain = (target.gainDb * 100f).toInt().coerceIn(range[0].toInt(), range[1].toInt())
            eq.setBandLevel(index, gain.toShort())
        }
    }

    override val running: Boolean get() = eq.hasControl() && eq.enabled
    override fun enable(on: Boolean) {
        check(eq.hasControl() && eq.setEnabled(on) == AudioEffect.SUCCESS && eq.enabled == on)
    }
    override fun close() = eq.dispose()
}
