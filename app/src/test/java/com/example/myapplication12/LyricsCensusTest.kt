package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.media.LrcParser
import com.example.myapplication12.media.TagReader
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 诊断用：全歌单普查“时间戳格式吃不住导致丢行”。
 *
 * 丢行的后果很直观——歌词会**跳着显示**：某几句永远不出现，或者高亮突然跳到很远的下一句，
 * 用户看到的就是“歌词是乱的”。所以这里用宽松正则统计原始时间戳数量，
 * 和实际解析出的行数对比，把不一致的歌挑出来。
 */
class LyricsCensusTest {
    @org.junit.Before
    fun onlyLocalFixture() {
        assumeTrue("只对显式启用的回环测试服务运行", Config.BASE_URL == "http://127.0.0.1:31415")
    }


    /** 宽松：分钟 1~3 位、秒 1~2 位、小数分隔符 . 或 :、小数 1~3 位 */
    private val permissive = Regex("""\[(\d{1,3}):(\d{1,2})(?:([.:])(\d{1,3}))?]""")

    /** 严格（当前 LrcParser 用的） */
    private val strict = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d+)?)]([^\[]*)""")

    @Test
    fun `census timestamp formats across the playlist`() {
        val html = Http.getText("${Config.BASE_URL}/music-list/${Config.PLAYLIST_PREFIX}", 8000)
        assumeTrue("后端不可达，跳过", html != null)
        val songs = PlaylistApi.parseSongs(html!!)

        var scanned = 0
        var withLyrics = 0
        var anomalies = 0

        songs.take(24).forEach { song ->
            val bytes = Http.getBytes(song.url, Config.METADATA_RANGE_BYTES, 30000) ?: return@forEach
            val raw = TagReader.read(bytes).lyrics ?: return@forEach
            scanned++
            if (!LrcParser.looksLikeLrc(raw)) return@forEach
            withLyrics++

            val permissiveCount = permissive.findAll(raw).count()
            val strictCount = strict.findAll(raw).count()
            val parsed = LrcParser.parse(raw).size

            if (strictCount != permissiveCount) {
                anomalies++
                // 找出宽松正则能匹配、严格正则匹配不到的样本
                val odd = permissive.findAll(raw).map { it.value }.distinct()
                    .filter { m -> !strict.containsMatchIn("$m" + "x") }
                    .take(6).toList()
                println(
                    "[census] ⚠ ${song.name}: 原始时间戳(宽松)=$permissiveCount 严格=$strictCount 解析行数=$parsed\n" +
                        "          严格正则吃不下的样本: $odd",
                )
            }
        }
        println("[census] 扫描 ${songs.take(24).size} 首，成功取到标签 $scanned 首，含歌词 $withLyrics 首，格式异常 $anomalies 首")
    }
}
