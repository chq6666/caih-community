package com.example.myapplication12

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.example.myapplication12.media.AdvancedSession
import com.example.myapplication12.media.SoundMode
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 28)
class SoundSessionTest {
    @Test fun profilesAttachUpdateBypassAndReleaseOnTheSameAudioTrack() {
        assumeTrue("ROM has no dynamics processor",
            AudioEffect.queryEffects().any { it.type == AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING })
        val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setSampleRate(48000).build()
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(format).setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(19200).build()
        try {
            val silence = ShortArray(9600)
            assertEquals(silence.size, track.write(silence, 0, silence.size))
            assertEquals(AudioTrack.SUCCESS, track.setLoopPoints(0, 4800, -1))
            track.play()
            val originalSessionId = track.audioSessionId
            SoundMode.entries.filter { it.advanced }.forEach { mode ->
                AdvancedSession(originalSessionId, mode, mode.defaultThreshold, 0f).use { session ->
                    assertTrue(session.running)
                    session.update(mode.defaultThreshold - 3, 20f)
                    session.enable(false)
                    assertFalse(session.running)
                    session.enable(true)
                    assertTrue(session.running)
                }
                assertEquals(originalSessionId, track.audioSessionId)
                assertEquals(AudioTrack.PLAYSTATE_PLAYING, track.playState)
            }
        } finally {
            track.release()
        }
    }
}
