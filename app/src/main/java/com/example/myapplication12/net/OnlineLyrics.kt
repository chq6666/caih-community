package com.example.myapplication12.net

import com.example.myapplication12.media.LrcParser
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Used only after explicit selection in the lyric search dialog. No local URL or playlist identity is sent. */
internal object OnlineLyrics {
    fun fetch(trackId: Long): String? {
        if (trackId <= 0) return null
        val http = URL("https://music.163.com/api/song/lyric?id=$trackId&lv=1&kv=1&tv=-1")
            .openConnection() as HttpURLConnection
        return try {
            http.instanceFollowRedirects = false
            http.connectTimeout = 5000
            http.readTimeout = 8000
            http.setRequestProperty("Referer", "https://music.163.com/")
            http.setRequestProperty("User-Agent", "Mozilla/5.0")
            http.setRequestProperty("Accept-Encoding", "gzip")
            if (http.responseCode != 200) return null
            val bytes = Http.decodedBody(http.inputStream, http.contentEncoding, 1024 * 1024)
            parse(JSONObject(String(bytes, Charsets.UTF_8)))
        } finally { http.disconnect() }
    }

    internal fun parse(json: JSONObject): String? {
        if (json.optInt("code") != 200 || json.optBoolean("nolyric") || json.optBoolean("uncollected")) return null
        fun lyric(field: String) = json.optJSONObject(field)?.optString("lyric").orEmpty().trim()
        val primary = lyric("lrc")
        val translated = lyric("tlyric")
        return when {
            LrcParser.parse(primary).isNotEmpty() ->
                if (translated != primary && LrcParser.parse(translated).isNotEmpty()) "$primary\n$translated" else primary
            LrcParser.parse(translated).isNotEmpty() -> translated
            else -> LrcParser.plainText(primary)
        }
    }
}
