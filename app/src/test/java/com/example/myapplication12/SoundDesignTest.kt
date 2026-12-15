package com.example.myapplication12

import com.example.myapplication12.media.SoundDesign
import com.example.myapplication12.media.SoundMode
import com.example.myapplication12.media.ToneSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import org.junit.Assert.*
import org.junit.Test

class SoundDesignTest {
    @Test fun cdMagnitudeTracksTheAnalogReferenceAcrossTheAudibleBand() {
        val bands = SoundDesign.equalizer(SoundMode.CD)
        var worstError = 0.0
        for (hz in 20..20000) {
            val w = 2.0 * PI * hz
            val target = 20.0 * log10(hypot(1.0, w * 15e-6) / hypot(1.0, w * 50e-6))
            val programmed = bands.first { hz <= it.upperHz }.gainDb
            worstError = maxOf(worstError, abs(target - programmed))
        }
        println("CD band table, 20..20000 Hz: max magnitude error = $worstError dB")
        assertTrue("max error $worstError dB", worstError < 0.30)
        assertTrue(bands.zipWithNext().all { (a, b) -> a.upperHz < b.upperHz && a.gainDb > b.gainDb })
    }

    @Test fun referenceAndLouderListeningAreFlat() {
        for (level in listOf(-20f, -15f, 0f)) {
            val drop = SoundDesign.volumeDrop(-20f, level)
            assertEquals(0f, drop, 0f)
            assertTrue(SoundDesign.equalizer(SoundMode.QUIET, drop).all { it.gainDb == 0f })
        }
    }

    @Test fun quietContourScalesWithoutPositiveGain() {
        val full = SoundDesign.equalizer(SoundMode.QUIET, 20f)
        val half = SoundDesign.equalizer(SoundMode.QUIET, SoundDesign.volumeDrop(-20f, -30f))
        assertEquals(5f, full.first().gainDb - full.minOf { it.gainDb }, 0.001f)
        assertEquals(2f, full.last().gainDb - full.minOf { it.gainDb }, 0.001f)
        full.zip(half).forEach { (a, b) ->
            assertEquals(a.upperHz, b.upperHz, 0f)
            assertTrue(a.gainDb <= 0f)
            assertEquals(a.gainDb / 2, b.gainDb, 0.001f)
        }
        assertEquals(20f, SoundDesign.volumeDrop(-12f, -60f), 0f)
        assertEquals(20f, SoundDesign.volumeDrop(-12f, Float.NEGATIVE_INFINITY), 0f)
    }

    // Nominal steady-state transfer for test tones outside the soft knee. Android owns
    // the actual detector, attack/release envelope and per-device rendering.
    private fun outputDb(mode: SoundMode, toneHz: Int, level: Float): Float {
        val band = SoundDesign.compressors(mode, mode.defaultThreshold).first { toneHz <= it.upperHz }
        return if (level < band.thresholdDb) level else band.thresholdDb + (level - band.thresholdDb) / band.ratio
    }

    @Test fun deEsserOnlyReducesStrongContentInsideTheDetectionBand() {
        assertEquals(-36f, outputDb(SoundMode.DE_ESS, 6500, -36f), 0.001f)
        assertEquals(-19.2f, outputDb(SoundMode.DE_ESS, 6500, -12f), 0.001f)
        for (hz in listOf(1000, 4400, 12000)) assertEquals(-12f, outputDb(SoundMode.DE_ESS, hz, -12f), 0.001f)
    }

    @Test fun bassControlPreservesQuietBassAndHigherInstruments() {
        assertEquals(-30f, outputDb(SoundMode.BASS, 80, -30f), 0.001f)
        assertEquals(-10f, outputDb(SoundMode.BASS, 80, -4f), 0.001f)
        assertEquals(-4f, outputDb(SoundMode.BASS, 1000, -4f), 0.001f)
        val band = SoundDesign.compressors(SoundMode.BASS, -16).first()
        assertEquals(25f, band.attackMs, 0f)
        assertEquals(180f, band.releaseMs, 0f)
    }

    @Test fun sensitivityChangesOnlyTheWorkingBandAndClampsAtBothEnds() {
        listOf(SoundMode.DE_ESS, SoundMode.BASS).forEach { mode ->
            val low = SoundDesign.compressors(mode, Int.MIN_VALUE)
            val high = SoundDesign.compressors(mode, Int.MAX_VALUE)
            assertEquals(mode.thresholdRange.first.toFloat(), low.single { it.ratio > 1 }.thresholdDb, 0f)
            assertEquals(mode.thresholdRange.last.toFloat(), high.single { it.ratio > 1 }.thresholdDb, 0f)
            assertEquals(low.filter { it.ratio == 1f }, high.filter { it.ratio == 1f })
        }
    }

    @Test fun enhancementsAreDistinctAndReserveHeadroomEvenAtMaximum() {
        val profiles = SoundMode.entries.filter { it.creative }
        assertEquals(4, profiles.map { SoundDesign.equalizer(it) }.distinct().size)
        profiles.forEach { mode ->
            for (mix in listOf(0, 25, 75, 100, 200)) for (bass in -4..4) for (vocal in -4..4) for (high in -4..4) {
                val eq = SoundDesign.equalizer(mode, tone = ToneSettings(mix, bass, vocal, high))
                assertTrue(eq.all { it.gainDb in -14f..0f })
                assertTrue(eq.zipWithNext().all { (a, b) -> a.upperHz < b.upperHz })
                if (mix == 0) assertTrue(eq.all { it.gainDb == 0f })
            }
        }
        val punch = SoundDesign.equalizer(SoundMode.PUNCH)
        assertTrue(punch[1].gainDb - punch[5].gainDb >= 5)
        val voice = SoundDesign.equalizer(SoundMode.VOCAL)
        assertTrue(voice[7].gainDb > voice[1].gainDb + 3)
        val air = SoundDesign.equalizer(SoundMode.AIR)
        assertTrue(air.last().gainDb > air[5].gainDb + 4)
    }

    @Test fun unusedStagesStayOutOfTheChain() {
        SoundMode.entries.forEach { mode ->
            val eq = SoundDesign.equalizer(mode)
            val mbc = SoundDesign.compressors(mode, mode.defaultThreshold)
            assertEquals(mode == SoundMode.QUIET || mode == SoundMode.CD || mode.creative, eq.isNotEmpty())
            assertEquals(mode.adjustable, mbc.isNotEmpty())
            if (mbc.isNotEmpty()) {
                assertEquals(20000f, mbc.last().upperHz, 0f)
                assertTrue(mbc.zipWithNext().all { (a, b) -> a.upperHz < b.upperHz })
            }
        }
    }
}
