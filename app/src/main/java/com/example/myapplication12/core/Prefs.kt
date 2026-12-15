package com.example.myapplication12.core

import android.content.Context

/**
 * 对应网页里的 localStorage：
 *   darkMode / selectedPlaylist / lt_userId
 */
class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("caih_music", Context.MODE_PRIVATE)

    var server: String?
        get() = sp.getString("selectedServer", null)
        set(value) = sp.edit().putString("selectedServer", value).apply()

    private fun key(name: String): String {
        val base = Config.BASE_URL
        return if (base == Config.defaultServer) name else "$name@$base"
    }

    var darkMode: Boolean
        get() = sp.getBoolean(KEY_DARK, false)
        set(value) = sp.edit().putBoolean(KEY_DARK, value).apply()

    var selectedPlaylist: String?
        get() = sp.getString(key(KEY_PLAYLIST), null)
        set(value) = sp.edit().putString(key(KEY_PLAYLIST), value ?: Config.PLAYLIST_PREFIX).apply()

    var listenUserId: String?
        get() = sp.getString(key(KEY_LT_USER_ID), null)
        set(value) = sp.edit().putString(key(KEY_LT_USER_ID), value.orEmpty()).apply()

    /**
     * 歌词偏移（秒）：正值 = 歌词提前显示，负值 = 歌词延后显示。
     * 用来校正设备输出延迟、或歌词文件本身与原曲版本对不齐的情况（各家音乐 APP 都有这个）。
     */
    var lyricOffsetSec: Float
        get() = sp.getFloat(KEY_LYRIC_OFFSET, 0f)
        set(value) = sp.edit().putFloat(KEY_LYRIC_OFFSET, value).apply()

    var sourceId: String?
        get() = sp.getString(key("cloudSource"), null)
        set(value) = sp.edit().putString(key("cloudSource"), value).apply()

    var cloudJob: String?
        get() = sp.getString(key("cloudJob"), null)
        set(value) = sp.edit().putString(key("cloudJob"), value).apply()

    /** Local storage is an explicit, device-wide choice. */
    var audioCacheEnabled: Boolean
        get() = sp.getBoolean("audioCacheEnabled", false)
        set(value) = sp.edit().putBoolean("audioCacheEnabled", value).apply()

    var audioCacheLimitMb: Int
        get() = sp.getInt("audioCacheLimitMb", CacheCapacity.DEFAULT_MB)
            .takeIf { it > 0 } ?: CacheCapacity.DEFAULT_MB
        set(value) {
            require(value > 0)
            sp.edit().putInt("audioCacheLimitMb", value).apply()
        }

    var streamMode: String
        get() = sp.getString("streamMode", "auto") ?: "auto"
        set(value) = sp.edit().putString("streamMode", value).apply()

    companion object {
        private const val KEY_DARK = "darkMode"
        private const val KEY_PLAYLIST = "selectedPlaylist"
        private const val KEY_LT_USER_ID = "lt_userId"
        private const val KEY_LYRIC_OFFSET = "lyricOffsetSec"
    }
}
