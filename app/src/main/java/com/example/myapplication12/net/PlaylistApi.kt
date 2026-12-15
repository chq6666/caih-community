package com.example.myapplication12.net

import com.example.myapplication12.core.Config
import com.example.myapplication12.core.DiscoveryResult
import com.example.myapplication12.core.Playlist
import com.example.myapplication12.core.Song
import com.example.myapplication12.core.StopReason
import java.net.URLEncoder

/**
 * 对应 server.js 的两个路由：
 *   GET /music-list/:playlistId  → `<ul id="playlist"><li data-src="/music/x.mp3">名字</li>...</ul>`
 *   GET /lyrics/:playlistId/:song → 该歌曲的 .lrc 文本（可选回退，网页端只用内嵌标签）
 *
 * 歌单在网页里是写死的（music / music1 / music2 / music3），APP 里改成
 * 从 `music` 开始按 music1、music2 …… 顺序探测，直到第一次请求失败为止。
 */
object PlaylistApi {

    private val LI_RE = Regex(
        """<li\s+[^>]*data-src\s*=\s*"([^"]*)"[^>]*>(.*?)</li>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )

    /** 第 i 个歌单目录名：music, music1, music2 ... */
    fun playlistIdAt(i: Int): String = if (i == 0) Config.PLAYLIST_PREFIX else "${Config.PLAYLIST_PREFIX}$i"

    fun musicListUrl(playlistId: String): String = "${Config.BASE_URL}/music-list/${pathEncode(playlistId)}"

    fun lyricsUrl(playlistId: String, songBaseName: String, urlQuery: String = ""): String =
        "${Config.BASE_URL}/lyrics/${pathEncode(playlistId)}/${pathEncode(songBaseName)}$urlQuery"

    /** path segment 编码：空格要变成 %20 而不是 +（服务端按路径参数解析） */
    fun pathEncode(s: String): String =
        URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** 解析音乐列表接口返回的 HTML 片段 */
    fun parseSongs(html: String, urlQuery: String = ""): List<Song> =
        LI_RE.findAll(html).filter { it.groupValues[1].isNotBlank() }.mapIndexed { i, m ->
            // 服务器模板里 data-src 是未编码的原始文件名（空格裸露、还可能有中文顿号等）。
            // java.net.HttpURLConnection 把这些原样放进请求行：裸空格被 node 的 llhttp
            // 直接 400，非 Latin-1 字符（U+3001 之类）被 ISO-8859-1 替换成 '?' 变 404。
            // 所以 src 必须做一次完整的路径编码（已有的 %XX 序列保留原样）再交给 URL。
            Song(
                index = i,
                name = unescapeHtml(m.groupValues[2].trim()),
                src = encodeSrcPath(m.groupValues[1].trim()),
                urlQuery = urlQuery,
                compactTags = m.value.substringBefore('>').contains("data-tags=\"1\""),
            )
        }.toList()

    /**
     * URL 路径编码：unreserved 字符与 '/'、已有的 %XX 序列原样保留，
     * 其余字符（空格、括号、非 ASCII 文件名……）按 UTF-8 百分号编码。
     */
    fun encodeSrcPath(src: String): String {
        val sb = StringBuilder(src.length + 24)
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c == '%' && i + 2 < src.length && src[i + 1].isHexDigit() && src[i + 2].isHexDigit() -> {
                    sb.append(src, i, i + 3)
                    i += 3
                }

                c == '/' || c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-_.~" -> {
                    sb.append(c)
                    i++
                }

                else -> {
                    val next = src.offsetByCodePoints(i, 1)
                    sb.append(pathEncode(src.substring(i, next)).replace("*", "%2A"))
                    i = next
                }
            }
        }
        return sb.toString()
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /**
     * 请求失败（非 2xx / 超时 / 断网）返回 null；成功但目录为空返回空列表。
     * @param urlQuery 私有用户歌单需要 "?u=<主人>"（列表接口和音频文件都要带）
     */
    internal data class SongResult(val songs: List<Song>?, val denied: Boolean = false)

    internal fun requestSongs(playlistId: String, timeoutMs: Int, urlQuery: String): SongResult {
        val reply = Http.request(musicListUrl(playlistId) + urlQuery, timeoutMs = timeoutMs)
            ?: return SongResult(null)
        if (!reply.isOk) return SongResult(null, reply.code in setOf(401, 403, 404, 410))
        val html = reply.text
        val parsed = parseSongs(html, urlQuery)
        // A captive portal, blank body or truncated page is not an authoritative empty directory.
        if (parsed.isEmpty() && !Regex("""(?is)<ul\b[^>]*>\s*</ul>""").containsMatchIn(html))
            return SongResult(null)
        if (html.contains("<ul", true) && !html.contains("</ul>", true)) return SongResult(null)
        return SongResult(parsed)
    }

    fun fetchSongs(playlistId: String, timeoutMs: Int = 12000, urlQuery: String = ""): List<Song>? =
        requestSongs(playlistId, timeoutMs, urlQuery).songs

    /**
     * 顺序探测歌单，直到第一次请求失败（或者线上服务端对不存在的目录也返回 200 空列表时，
     * 用“空列表”作为停止信号）。
     */
    fun discover(scanLimit: Int = Config.PLAYLIST_SCAN_LIMIT, timeoutMs: Int = 12000): DiscoveryResult {
        val playlists = ArrayList<Playlist>()
        val probed = ArrayList<String>()
        var reason = StopReason.LIMIT_REACHED

        for (i in 0 until scanLimit) {
            val id = playlistIdAt(i)
            probed += id
            val songs = fetchSongs(id, timeoutMs)
            if (songs == null) {
                reason = StopReason.REQUEST_FAILED
                break
            }
            if (songs.isEmpty()) {
                reason = StopReason.EMPTY_PLAYLIST
                break
            }
            playlists += Playlist(id = id, songs = songs)
        }
        return DiscoveryResult(playlists = playlists, probed = probed, stopReason = reason)
    }

    /** 歌词回退接口：服务端读 `<playlistId>/<song>.lrc`，404 返回 null */
    fun fetchLyrics(playlistId: String, songBaseName: String): String? =
        Http.getText(lyricsUrl(playlistId, songBaseName), 10000)

    private fun unescapeHtml(s: String): String = s
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")
}
