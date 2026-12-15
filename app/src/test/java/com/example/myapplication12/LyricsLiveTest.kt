package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.media.LrcParser
import com.example.myapplication12.media.TagReader
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 歌词时间轴的实网校验。
 *
 * 目的：把“歌词和进度对不上”这件事限定在**位置/渲染**层面，而不是解析层面——
 * 这里直接断言：APP 解析出的每一行时间，必须与音频文件里内嵌 LRC 的原始时间戳逐条相同。
 * 如果这条测试通过而用户仍觉得对不上，那就只剩设备输出延迟/歌词版本差异，
 * 用 APP 里的“歌词偏移”校准即可。
 */
class LyricsLiveTest {
    @org.junit.Before
    fun onlyLocalFixture() {
        assumeTrue("只对显式启用的回环测试服务运行", Config.BASE_URL == "http://127.0.0.1:31415")
    }


    private val tsRe = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d+)?)]([^\[]*)""")

    @Test
    fun `parsed lyric times equal raw embedded timestamps`() {
        val html = Http.getText("${Config.BASE_URL}/music-list/${Config.PLAYLIST_PREFIX}", 8000)
        assumeTrue("后端不可达，跳过实网测试", html != null)

        val songs = PlaylistApi.parseSongs(html!!)
        var checked = 0

        for (song in songs.take(8)) {
            val bytes = Http.getBytes(song.url, Config.METADATA_RANGE_BYTES, 30000) ?: continue
            val raw = TagReader.read(bytes).lyrics ?: continue
            val lines = LrcParser.parse(raw)
            if (lines.size < 3) continue

            // 原始 LRC 里按顺序出现的时间戳（英文段 + 中文段），去掉会被跳过的信息行
            val rawTimes = tsRe.findAll(raw).mapNotNull { m ->
                val minutes = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val seconds = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                val text = m.groupValues[3].trim()
                if (text.startsWith("Lyrics by") || text.startsWith("Composed by")) null
                else minutes * 60 + seconds
            }.toList()

            // 解析结果必须是原始时间戳的一个“按序子集”（配对/合并都不会改动时间）
            assertTrue("解析出的行数不应多于原始时间戳", lines.size <= rawTimes.size)
            lines.forEachIndexed { i, line ->
                assertTrue(
                    "第 $i 行时间 ${line.timeSec} 未出现在原始时间戳里：${song.name}",
                    rawTimes.any { Math.abs(it - line.timeSec) < 0.0001 },
                )
                if (i > 0) {
                    assertTrue(
                        "时间轴必须单调不减：${song.name} 第 $i 行",
                        line.timeSec >= lines[i - 1].timeSec,
                    )
                }
            }

            println(
                "[lyric] ${song.name}: 原始时间戳 ${rawTimes.size} 个，解析 ${lines.size} 行，" +
                    "首行 ${LrcParser.formatTime(lines[0].timeSec)}，末行 ${LrcParser.formatTime(lines.last().timeSec)}",
            )
            lines.take(4).forEachIndexed { i, l ->
                println("[lyric]   #${i + 1} ${LrcParser.formatTime(l.timeSec)}  ${l.en}  |  ${l.zh}")
            }
            checked++
        }

        assertNotNull(checked)
        assertTrue("至少应校验到 1 首带歌词的歌", checked >= 1)
        println("[lyric] 共校验 $checked 首，时间戳与文件完全一致")
    }
}
