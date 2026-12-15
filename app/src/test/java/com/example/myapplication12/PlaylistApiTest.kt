package com.example.myapplication12

import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 歌单接口解析（server.js 的 /music-list/:playlistId 返回的 HTML 片段）。
 * 样例取自真实服务端响应，注意 data-src 是 URL 编码过的路径。
 */
class PlaylistApiTest {

    private val sampleHtml =
        """<ul id="playlist">""" +
            """<li data-src="/music/2268.%20-%20DInxm%20Robinson.mp3">2268. - DInxm Robinson</li>""" +
            """<li data-src="/music/24%2C7%2C%20365%20-%20Elijah%20Woods.mp3">24,7, 365 - Elijah Woods</li>""" +
            """<li data-src="/music/%E6%A9%99%E5%AD%90%E5%91%B3%E7%9A%84%E5%A4%95%E9%98%B3%20-%20DInxm%20Robinson.mp3">橙子味的夕阳 - DInxm Robinson</li>""" +
            """</ul>"""

    @Test
    fun `li items become songs with index name and src`() {
        val songs = PlaylistApi.parseSongs(sampleHtml)
        assertEquals(3, songs.size)
        assertEquals("2268. - DInxm Robinson", songs[0].name)
        assertEquals("/music/2268.%20-%20DInxm%20Robinson.mp3", songs[0].src)
        assertEquals(0, songs[0].index)
        assertEquals("橙子味的夕阳 - DInxm Robinson", songs[2].name)
    }

    @Test
    fun `song url keeps server percent encoding`() {
        val song = PlaylistApi.parseSongs(sampleHtml)[1]
        assertEquals(
            "${com.example.myapplication12.core.Config.BASE_URL}/music/24%2C7%2C%20365%20-%20Elijah%20Woods.mp3",
            song.url,
        )
        assertEquals("mp3", song.extension)
        assertEquals("24,7, 365 - Elijah Woods", song.baseName)
    }

    @Test
    fun `empty playlist html returns empty list`() {
        assertEquals(0, PlaylistApi.parseSongs("""<ul id="playlist"></ul>""").size)
    }

    @Test
    fun `path encoding uses percent escapes not plus`() {
        assertEquals("a%20b%26c.mp3", PlaylistApi.pathEncode("a b&c.mp3"))
        assertEquals("%E5%88%9D%E6%99%B4", PlaylistApi.pathEncode("初晴"))
    }

    @Test
    fun `raw unicode and existing escapes produce a playable path`() {
        assertEquals(
            "/music/%E9%9B%A8%20%F0%9F%8C%99%2B%20%231.mp3",
            PlaylistApi.encodeSrcPath("/music/雨 🌙+%20#1.mp3"),
        )
    }

    @Test
    fun `playlist names are encoded as one path segment`() {
        val playlist = "yh我_A & B"
        val segment = "yh%E6%88%91_A%20%26%20B"
        assertEquals("${com.example.myapplication12.core.Config.BASE_URL}/music-list/$segment",
            PlaylistApi.musicListUrl(playlist))
        assertEquals("${com.example.myapplication12.core.Config.BASE_URL}/lyrics/$segment/%E9%9B%A8",
            PlaylistApi.lyricsUrl(playlist, "雨"))
    }

    @Test
    fun `skipped blank sources do not shift playback indices`() {
        val html = """<li data-src=" ">empty</li><li data-src="/music/b.mp3">B</li>"""
        val song = PlaylistApi.parseSongs(html).single()
        assertEquals("B", song.name)
        assertEquals(0, song.index)
    }

    @Test
    fun `playlist ids follow music music1 music2 pattern`() {
        assertEquals("music", PlaylistApi.playlistIdAt(0))
        assertEquals("music1", PlaylistApi.playlistIdAt(1))
        assertEquals("music12", PlaylistApi.playlistIdAt(12))
    }

    @Test
    fun `failed request returns null instead of empty list`() {
        // 请求失败必须与“歌单为空”区分开：探测逻辑靠 null 判断“第一次请求失败”
        assertNull(Http.getText("http://127.0.0.1:9/music-list/music", timeoutMs = 1500))
        assertNull(PlaylistApi.fetchLyrics("music", "no-such-song", ))
    }
}
