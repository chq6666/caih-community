package com.example.myapplication12.media

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.myapplication12.core.Diag
import kotlin.math.roundToInt

/** Owns only the current song's effect handles. All calls come from the playback/UI main thread. */
object ListeningEffects {
    private lateinit var prefs: SharedPreferences
    private lateinit var audio: AudioManager
    private var track: String? = null
    private var player: MediaPlayer? = null
    private var session: SessionEffects? = null
    private var appliedMode: SoundMode? = null
    private var appliedThreshold = 0
    private var appliedTone = ToneSettings()
    var tone by mutableStateOf(ToneSettings())
        private set
    private var appliedDrop = 0f
    private var failed = false
    private var lastRouteId: Int? = null

    var mode by mutableStateOf(SoundMode.ORIGINAL)
        private set
    var bypassed by mutableStateOf(false)
        private set
    var active by mutableStateOf(false)
        private set
    var threshold by mutableStateOf(0)
        private set
    var status by mutableStateOf("原声")
        private set
    var volume by mutableStateOf<VolumeReading?>(null)
        private set

    data class VolumeReading(val type: Int, val index: Int, val reference: Int, val max: Int, val drop: Float)

    fun init(context: Context) {
        prefs = context.getSharedPreferences("listening_effects", Context.MODE_PRIVATE)
        audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        bypassed = prefs.getBoolean("bypass", false)
        restoreMode()
    }

    fun selectTrack(key: String?) {
        if (track == key) return
        track = key
        restoreMode()
    }

    private fun restoreMode() {
        val saved = prefs.getString("mode", null)
        mode = if (track?.let { prefs.getBoolean("cd:$it", false) } == true) SoundMode.CD
            else SoundMode.entries.firstOrNull { it.name == saved && it != SoundMode.CD } ?: SoundMode.ORIGINAL
        readThreshold()
        refresh()
    }

    fun choose(next: SoundMode) {
        if (next.advanced && !next.creative && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val key = track
        if (next == SoundMode.CD && key == null) return
        prefs.edit().apply {
            if (next == SoundMode.CD) putBoolean("cd:$key", true) else {
                if (key != null) remove("cd:$key")
                putString("mode", next.name)
            }
            putBoolean("bypass", false)
        }.apply()
        mode = next
        bypassed = false
        failed = false
        readThreshold()
        refresh()
    }

    fun changeTone(value: ToneSettings) {
        if (!mode.creative) return
        tone = value.bounded()
        prefs.edit().putInt("$mode:mix", tone.intensity).putInt("$mode:bass", tone.bass)
            .putInt("$mode:vocal", tone.vocal).putInt("$mode:treble", tone.treble).apply()
        failed = false
        refresh()
    }

    private fun readThreshold() {
        tone = ToneSettings(prefs.getInt("$mode:mix", 75), prefs.getInt("$mode:bass", 0),
            prefs.getInt("$mode:vocal", 0), prefs.getInt("$mode:treble", 0)).bounded()
        threshold = prefs.getInt("threshold:${mode.name}", mode.defaultThreshold).coerceIn(mode.thresholdRange)
    }

    fun changeThreshold(value: Int) {
        if (!mode.adjustable) return
        threshold = value.coerceIn(mode.thresholdRange)
        prefs.edit().putInt("threshold:${mode.name}", threshold).apply()
        refresh()
    }

    fun compare() {
        if (mode == SoundMode.ORIGINAL) return
        bypassed = !bypassed
        prefs.edit().putBoolean("bypass", bypassed).apply()
        failed = false
        refresh()
    }

    fun calibrate() {
        if (mode != SoundMode.QUIET || Build.VERSION.SDK_INT < 28) return
        val mp = player ?: return
        val now = try { readVolume(mp) } catch (_: RuntimeException) { null } ?: return
        if (now.index == 0) return
        prefs.edit().putInt("reference:${now.type}", now.index).apply()
        failed = false
        refresh()
    }

    fun attach(prepared: MediaPlayer) {
        detach()
        player = prepared
        refresh()
    }

    fun detach() {
        player = null
        lastRouteId = null
        volume = null
        failed = false
        clearSession()
        status = restingStatus()
    }

    private fun clearSession() {
        runCatching { session?.close() }
        session = null
        appliedMode = null
        active = false
    }

    private fun restingStatus() = when {
        mode == SoundMode.ORIGINAL -> "原声"
        bypassed -> "原声对照中"
        else -> "已选定，等待歌曲就绪"
    }

    fun onPlaybackTick() {
        if (mode == SoundMode.ORIGINAL || bypassed) return
        if (Build.VERSION.SDK_INT >= 28) {
            val routeId = try { player?.routedDevice?.id } catch (_: RuntimeException) { null }
            if (routeId != null && routeId != lastRouteId) {
                lastRouteId = routeId
                failed = false
            }
        }
        if (!failed) refresh()
    }

    @RequiresApi(28)
    // getType() includes input-device constants. Lint cannot narrow its IntDef
    // after the runtime isSink check, which also covers new Bluetooth routes.
    @SuppressLint("WrongConstant")
    private fun readVolume(mp: MediaPlayer): VolumeReading? {
        val output = mp.routedDevice ?: return null
        // getStreamVolumeDb is defined only for an actual output route.
        if (!output.isSink || output.type == AudioDeviceInfo.TYPE_UNKNOWN) return null
        val type = output.type
        val stream = AudioManager.STREAM_MUSIC
        val min = audio.getStreamMinVolume(stream)
        val max = audio.getStreamMaxVolume(stream)
        if (max <= min || audio.isVolumeFixed) return null
        val defaultRef = (min + (max - min) * 0.65f).roundToInt().coerceIn(min + 1, max)
        val ref = prefs.getInt("reference:$type", defaultRef).coerceIn(min + 1, max)
        val index = audio.getStreamVolume(stream).coerceIn(min, max)
        val refDb = audio.getStreamVolumeDb(stream, ref, output.type)
        val actualDb = audio.getStreamVolumeDb(stream, index, output.type)
        if (!refDb.isFinite() || actualDb.isNaN() || actualDb == Float.POSITIVE_INFINITY) return null
        return VolumeReading(type, index, ref, max, SoundDesign.volumeDrop(refDb, actualDb))
    }

    private fun refresh() {
        val mp = player
        if (mode != SoundMode.QUIET) volume = null
        if (mode == SoundMode.ORIGINAL || mp == null) {
            clearSession()
            status = restingStatus()
            return
        }
        if (failed) return
        try {
            if (bypassed) {
                if (active) session?.enable(false)
                active = false
                status = restingStatus()
                return
            }
            if (mode.advanced && !mode.creative && Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                clearSession()
                status = "此音效需要 Android 9 或更新版本"
                return
            }
            if (mode == SoundMode.QUIET && Build.VERSION.SDK_INT >= 28) {
                volume = readVolume(mp)
                if (volume == null) {
                    clearSession()
                    status = "原声 · 等待可读取媒体音量的活动输出"
                    return
                }
            }
            val drop = volume?.drop ?: 0f
            if (appliedMode != mode) {
                clearSession()
                session = when {
                    mode == SoundMode.CLASSIC -> ClassicSession(mp.audioSessionId)
                    mode.creative -> {
                        val advanced = if (Build.VERSION.SDK_INT >= 28) try {
                            AdvancedSession(mp.audioSessionId, mode, threshold, drop, tone)
                        } catch (_: RuntimeException) { null } else null
                        advanced ?: BasicToneSession(mp.audioSessionId, mode, tone)
                    }
                    Build.VERSION.SDK_INT >= 28 -> AdvancedSession(mp.audioSessionId, mode, threshold, drop)
                    else -> return
                }
                appliedMode = mode
            } else {
                val current = checkNotNull(session)
                if (threshold != appliedThreshold || drop != appliedDrop || tone != appliedTone) current.update(threshold, drop, tone)
                if (!active) current.enable(true)
                check(current.running) { "效果器控制权或启用状态已改变" }
            }
            appliedThreshold = threshold
            appliedDrop = drop
            appliedTone = tone
            active = true
            status = when {
                mode.creative && tone.intensity == 0 -> "强度为零 · 原声"
                session is BasicToneSession -> "已启用 · 系统均衡器"
                mode == SoundMode.QUIET && drop == 0f -> "已接入 · 当前音量无需补偿"
                else -> "已接入当前歌曲"
            }
        } catch (e: RuntimeException) {
            clearSession()
            failed = true
            status = "当前输出未能启用所选处理。点选模式可重试。"
            Diag.log("FX", "${mode.name} · ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
