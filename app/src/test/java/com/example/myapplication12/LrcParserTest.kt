package com.example.myapplication12

import com.example.myapplication12.media.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 歌词解析（对应 index.html 的 parseLRC / extractLrcString / formatTime） */
class LrcParserTest {

    private val bilingual = """
        [ti:Test Song]
        [ar:Someone]
        [00:00.00]Lyrics by Foo
        [00:05.00]First English line
        [00:40.00]Second English line
        [01:15.00]Third English line
        [01:20.00]...
        [00:05.00]第一句中文
        [00:40.00]第二句中文
        [01:15.00]第三句中文
    """.trimIndent()

    @Test
    fun `bilingual lyrics are paired by timestamp`() {
        val lines = LrcParser.parse(bilingual)
        assertEquals(3, lines.size)
        assertEquals("First English line", lines[0].en)
        assertEquals("第一句中文", lines[0].zh)
        assertEquals(5.0, lines[0].timeSec, 0.001)
        assertEquals("Second English line", lines[1].en)
        assertEquals("第二句中文", lines[1].zh)
        assertEquals("Third English line", lines[2].en)
        assertEquals("第三句中文", lines[2].zh)
    }

    @Test
    fun `credit lines and separator are skipped`() {
        val lines = LrcParser.parse(bilingual)
        assertTrue(lines.none { it.en.startsWith("Lyrics by") })
        assertTrue(lines.none { it.en == "..." })
    }

    @Test
    fun `single language lrc still parses`() {
        val text = "[00:01.00]A\n[00:02.00]B\n[00:03.00]C"
        val lines = LrcParser.parse(text)
        assertEquals(3, lines.size)
        assertEquals("", lines[0].zh)
    }

    @Test
    fun `looksLikeLrc requires three timestamps`() {
        assertTrue(LrcParser.looksLikeLrc(bilingual))
        assertFalse(LrcParser.looksLikeLrc("[00:01.00]only one"))
        assertFalse(LrcParser.looksLikeLrc("plain text"))
        assertFalse(LrcParser.looksLikeLrc(null))
    }

    @Test
    fun `whole seconds colon fractions and enhanced words share the same clock`() {
        val raw = "\uFEFF[ar:歌手]\r\n[0:1]开头\r\n[00:12:34]<00:12.34>你<00:12.90>好\r\n" +
            "[00:14:007]<100,200,0>早<300,250,0>安\n<01:02.5>One <01:03>two"
        assertTrue(LrcParser.looksLikeLrc(raw))
        val lines = LrcParser.parse(raw)
        assertEquals(listOf("开头", "你好", "早安", "One two"), lines.map { it.en })
        assertEquals(1.0, lines[0].timeSec, 0.001)
        assertEquals(12.34, lines[1].timeSec, 0.001)
        assertEquals(14.007, lines[2].timeSec, 0.001)
        assertEquals(62.5, lines[3].timeSec, 0.001)
    }

    @Test
    fun `a repeated chorus cannot discard the following verse as a translation`() {
        val lines = LrcParser.parse("[00:01][01:28]副歌\n[00:10]A[00:11]B\n[01:05]保留[现场]版本")
        assertEquals(listOf("副歌", "A", "B", "保留[现场]版本", "副歌"), lines.map { it.en })
        assertEquals(listOf(1.0, 10.0, 11.0, 65.0, 88.0), lines.map { it.timeSec })
        assertEquals(3, LrcParser.activeIndex(lines, 66.0))
    }

    @Test
    fun `interleaved and restarted translations preserve unmatched lines`() {
        val raw = "[00:01]A\n[00:01]甲\n[00:05]B\n[01:10]C\n[00:05:02]乙\n[00:08]间奏\n[01:09:99]丙"
        val lines = LrcParser.parse(raw)
        assertEquals(listOf("A", "B", "间奏", "C"), lines.map { it.en })
        assertEquals(listOf("甲", "乙", "", "丙"), lines.map { it.zh })
    }

    @Test
    fun `known plain lyrics retain genuine lines without manufacturing timestamps`() {
        val raw = "\uFEFF[ti:标题]\r\n[ar:歌手][al:专辑]\r\n[by:填词]\n[offset:20]\n" +
            "作词：作者\n\n 500 Miles \r\n  [副歌]等风来 \n\u0000"
        assertTrue(LrcParser.parse(raw).isEmpty())
        assertEquals("500 Miles\n[副歌]等风来", LrcParser.plainText(raw))
        assertEquals("仍然是歌词", LrcParser.plainText("[00:02]词：作者\n仍然是歌词"))
    }

    @Test
    fun `plain fallback never revives credits placeholders or error pages`() {
        for (raw in listOf(
            null, "", "  \r\n\uFEFF\u0000", "[ti:Song][ar:Someone]", "[00:01.00]词：作者\n[00:04]Lyrics by Writer",
            "作曲：作者\n编曲：作者", "[00:00:00]纯音乐，请欣赏", "此歌曲为纯音乐，请您欣赏！",
            "暂无歌词", "此歌曲为没有填词的纯音乐，请您欣赏", "暂无歌词，欢迎贡献歌词",
            "(Instrumental)", "Lyrics not found", "404 Not Found", "Cannot GET /lyrics/demo",
            "<!DOCTYPE html><html>[00:01]not lyrics</html>", "<p>bad gateway</p>", """{"error":"no lyrics"}""",
        )) {
            assertEquals(raw, null, LrcParser.plainText(raw))
            assertTrue(raw, LrcParser.parse(raw).isEmpty())
        }
    }

    @Test
    fun `formatTime matches web implementation`() {
        assertEquals("0:00", LrcParser.formatTime(0.0))
        assertEquals("0:07", LrcParser.formatTime(7.9))
        assertEquals("1:05", LrcParser.formatTime(65.2))
        assertEquals("12:00", LrcParser.formatTime(720.0))
    }

    @Test
    fun `active index follows playback position`() {
        // 解析后只剩 3 行有效歌词（Lyrics by / ... 会被跳过）：5.0s / 40.0s / 75.0s
        val lines = LrcParser.parse(bilingual)
        assertEquals(3, lines.size)
        assertEquals(0, LrcParser.activeIndex(lines, 0.0))
        assertEquals(0, LrcParser.activeIndex(lines, 4.9))
        assertEquals(0, LrcParser.activeIndex(lines, 5.0))
        assertEquals(0, LrcParser.activeIndex(lines, 39.9))
        assertEquals(1, LrcParser.activeIndex(lines, 40.0))
        assertEquals(2, LrcParser.activeIndex(lines, 75.0))
        assertEquals(2, LrcParser.activeIndex(lines, 9999.0))
    }

    @Test
    fun `chinese production credits and translation disclaimer are skipped`() {
        // 取自真实文件（梦回还 - 呦猫UNEKO）：制作信息被当成歌词显示，看着就是“乱”
        val text = """
            [00:00.0]梦回还 - 呦猫UNEKO
            [00:06.980]词：浓缩排骨
            [00:13.970]曲：战场原妖精
            [00:20.950]编曲：SUTEIMA
            [00:27.941]持有一半的梦尚未回还
            [00:31.309]许三生缘定的千万羁绊
            [00:34.326]一条殊途 绝不回转
        """.trimIndent()
        val lines = LrcParser.parse(text)
        assertEquals(4, lines.size) // 标题行保留（与网页一致），3 条制作信息被过滤
        assertTrue(lines.none { it.en.startsWith("词：") || it.en.startsWith("曲：") || it.en.startsWith("编曲：") })
        assertEquals("持有一半的梦尚未回还", lines[1].en)
        assertEquals(27.941, lines[1].timeSec, 0.001)
    }

    @Test
    fun `no line is highlighted before the first timestamp`() {
        // 实测某首歌首句在 0:45：前奏期间不应该高亮“还没唱到”的那一句
        val text = "[00:45.00]第一句\n[00:50.00]第二句\n[00:55.00]第三句"
        val lines = LrcParser.parse(text)
        assertEquals(3, lines.size)
        assertEquals(-1, LrcParser.activeIndexOrNone(lines, 0.0))
        assertEquals(-1, LrcParser.activeIndexOrNone(lines, 44.9))
        assertEquals(0, LrcParser.activeIndexOrNone(lines, 45.0))
        assertEquals(2, LrcParser.activeIndexOrNone(lines, 60.0))
        // 通知栏那条链路仍然沿用“取最近一句”的语义
        assertEquals(0, LrcParser.activeIndex(lines, 0.0))
    }

    @Test
    fun `notification line prefers the translation`() {
        val lines = LrcParser.parse(bilingual)
        assertEquals("第一句中文", LrcParser.activeLineText(lines, 5.0))
        assertEquals("第三句中文", LrcParser.activeLineText(lines, 80.0))
        assertEquals(null, LrcParser.activeLineText(emptyList(), 1.0))
    }

    @Test
    fun `synced lyric entries become lrc text`() {
        val lrc = LrcParser.fromSyncedEntries(listOf(1.5 to "hello", 62.25 to "world"))
        val parsed = LrcParser.parse(lrc)
        assertEquals(2, parsed.size)
        assertEquals("hello", parsed[0].en)
        assertEquals(1.5, parsed[0].timeSec, 0.02)
        assertEquals("world", parsed[1].en)
        assertEquals(62.25, parsed[1].timeSec, 0.02)
        val end = LrcParser.fromSyncedEntries(listOf(59.999 to "minute"))
        assertEquals(59.999, LrcParser.parse(end).single().timeSec, 0.0001)
    }
}
