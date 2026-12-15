package com.example.myapplication12

import android.app.Application
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Diag

class MusicApp : Application() {

    /**
     * 音频输出设备变化**只记录、不暂停**。
     *
     * 上一版在这里做“拔耳机就暂停”，用的是 ACTION_AUDIO_BECOMING_NOISY 广播；
     * 换成设备回调后依然有风险：部分 ROM 在息屏/解锁时会重建蓝牙或音频路由，
     * 于是“外接设备被移除”被误判，音乐就被自动暂停了 —— 这正是 BUG2 的一种可能成因。
     * 网页端本来也没有这个行为，所以这里退化成纯日志：既能保住诊断信息，
     * 又不会在用户没动手的情况下暂停播放。
     */
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            Diag.log("AUDIO", "输出设备新增: ${describe(addedDevices)}")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            Diag.log("AUDIO", "输出设备移除: ${describe(removedDevices)}（不做暂停，仅供参考）")
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppController.init(this)

        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            Diag.log("APP", "音频设备回调已注册")
        } catch (_: Throwable) {
        }
    }

    private fun describe(devices: Array<out AudioDeviceInfo>?): String =
        devices?.joinToString(", ") { "${it.type}:${it.productName}" } ?: "-"
}
