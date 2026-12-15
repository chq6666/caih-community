package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.media.LrcParser
import com.example.myapplication12.media.TagReader
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 诊断用（不参与断言）：把真实音频里的歌词结构和解析结果打出来，
 * 用来定位“歌词看起来是乱的”到底乱在哪一层。
 */
class LyricsInspectTest {
    @org.junit.Before
    fun onlyLocalFixture() {
        assumeTrue("只对显式启用的回环测试服务运行", Config.BASE_URL == "http://127.0.0.1:31415")
    }


    private val tsRe = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d+)?)]([^\[]*)""")

    @Test
    fun `dump lyric structure for the first songs`() {
        val html = Http.getText("${Config.BASE_URL}/music-list/${Config.PLAYLIST_PREFIX}", 8000)
        assumeTrue("后端不可达，跳过", html != null)
        val songs = PlaylistApi.parseSongs(html!!)

        songs.take(12).forEach { song ->
            val bytes = Http.getBytes(song.url, Config.METADATA_RANGE_BYTES, 30000) ?: return@forEach
            val id3ver = if (bytes.size > 4 && bytes[0] == 'I'.code.toByte() &&
                bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
            ) {
                "ID3v2.${bytes[3]}"
            } else {
                "非ID3"
            }
            val tags = TagReader.read(bytes)
            val raw = tags.lyrics
            val lines = LrcParser.parse(raw)

            // 原始文本里的时间戳（含中文段），以及“倒退”发生的位置
            val rawTimes = tsRe.findAll(raw ?: "").mapNotNull { m ->
                val mm = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val ss = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                mm * 60 + ss
            }.toList()
            val splits = rawTimes.zipWithNext().count { (a, b) -> b < a - 30 }

            // 服务端 .lrc 是否存在
            val lrc = PlaylistApi.fetchLyrics(Config.PLAYLIST_PREFIX, song.baseName)
            val lrcLines = if (lrc != null) LrcParser.parse(lrc).size else -1

            println(
                "[dump] ${song.name}\n" +
                    "       容器=$id3ver 标签文本=${raw?.length ?: 0}字 原始时间戳=${rawTimes.size}个 " +
                    "倒退点=$splits 解析行数=${lines.size} 服务端lrc=${if (lrc == null) "无" else "${lrc.length}字/${lrcLines}行"}",
            )
            println("       帧列表: ${TagReader.debugFrameList(bytes).take(300)}")
            if (raw != null) {
                // 只打印真正带时间戳的行（原始文本长什么样，一眼就能看出时间轴是真是假）
                val stamped = raw.lineSequence().filter { tsRe.containsMatchIn(it) }.take(10).toList()
                stamped.forEach { println("       原始: $it") }
            }
            lines.take(5).forEachIndexed { i, l ->
                println("       解析#${i + 1} ${LrcParser.formatTime(l.timeSec)} 「${l.en}」/「${l.zh}」")
            }
            if (lines.size > 5) {
                lines.takeLast(2).forEachIndexed { i, l ->
                    println("       解析末${i + 1} ${LrcParser.formatTime(l.timeSec)} 「${l.en}」/「${l.zh}」")
                }
            }
        }
    }
}
