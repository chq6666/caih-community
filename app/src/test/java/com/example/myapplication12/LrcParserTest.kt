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
    }
}
