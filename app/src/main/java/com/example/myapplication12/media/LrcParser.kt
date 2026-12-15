package com.example.myapplication12.media

import com.example.myapplication12.core.LyricsLine

/**
 * LRC 解析，逻辑与网页里的 `parseLRC()` 一一对应：
 *
 * 酷我风格的歌词文件里，前面是英文（原词）时间轴，中间出现一次时间戳“倒退”>30s，
 * 之后是中文翻译时间轴。检测到这次倒退就把两部分配对成 {time, en, zh}。
 */
object LrcParser {

    private val TS_RE = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d+)?)]([^\[]*)""")
    private val LRC_HINT_RE = Regex("""\[\d{1,2}:\d{2}[.:]\d+]""")

    /**
     * 一定不显示的行：制作信息、翻译声明、分隔符。
     *
     * 网页版只过滤了英文的 `Lyrics by` / `Composed by` 等，但酷我系 LRC 里中文制作信息
     * （`词：xxx` `曲：xxx` `编曲：xxx`）和翻译声明（`以下歌词翻译由…提供`）同样会被排进时间轴，
     * 于是就出现“前奏里在唱 词：浓缩排骨”这种看着很乱的情况。这里一并过滤掉。
     */
    private val SKIP_PATTERNS = listOf(
        Regex("""^Lyrics\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^Composed\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^\s*\.\.\.\s*$"""),
        Regex("""^\d+/7[,\s]"""),
        Regex("""^Arrangement\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^Arranged\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^Produced\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^Mixed\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^Mastered\s+by""", RegexOption.IGNORE_CASE),
        Regex("""^(作词|作曲|编曲|制作人|监制|出品|录音|混音|母带|和声|吉他|贝斯|鼓|弦乐|统筹|企划|发行|OP|SP|ISRC)\s*[:：]"""),
        Regex("""^(词|曲)\s*[:：]"""),
        Regex("""^以下歌词翻译由"""),
        Regex("""^.*歌词翻译由.*提供$"""),
    )

    /** 判断一段文本是否“看起来像 LRC”（≥3 个时间戳），对应网页里的 extractLrcString */
    fun looksLikeLrc(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        return LRC_HINT_RE.findAll(text).take(3).count() >= 3
    }

    fun parse(lrcText: String?): List<LyricsLine> {
        if (lrcText.isNullOrEmpty()) return emptyList()

        data class Entry(val time: Double, val text: String)

        val all = ArrayList<Entry>()
        for (m in TS_RE.findAll(lrcText)) {
            val minutes = m.groupValues[1].toIntOrNull() ?: continue
            val seconds = m.groupValues[2].toDoubleOrNull() ?: continue
            val text = m.groupValues[3].replace(Regex("""[\r\n]+"""), "").trim()
            all += Entry(minutes * 60 + seconds, text)
        }
        if (all.isEmpty()) return emptyList()

        // 找分割点：时间戳往前跳 > 30s
        var splitIdx = -1
        for (i in 1 until all.size) {
            if (all[i].time < all[i - 1].time - 30) {
                splitIdx = i
                break
            }
        }

        val enRaw = if (splitIdx > 0) all.subList(0, splitIdx) else all
        val zhRaw = if (splitIdx > 0) all.subList(splitIdx, all.size) else emptyList()

        fun shouldSkip(t: String): Boolean =
            t.isEmpty() || SKIP_PATTERNS.any { it.containsMatchIn(t) }

        // 中文按 10ms 分桶，允许 ±2 桶（±20ms）的取整漂移
        val zhMap = HashMap<Int, String>()
        for (z in zhRaw) {
            if (shouldSkip(z.text)) continue
            val key = Math.round(z.time * 100).toInt()
            zhMap.putIfAbsent(key, z.text)
        }

        val result = ArrayList<LyricsLine>(enRaw.size)
        for (en in enRaw) {
            if (shouldSkip(en.text)) continue
            val key = Math.round(en.time * 100).toInt()
            val zh = zhMap[key] ?: zhMap[key + 1] ?: zhMap[key - 1]
                ?: zhMap[key + 2] ?: zhMap[key - 2] ?: ""
            result += LyricsLine(timeSec = en.time, en = en.text, zh = zh)
        }
        return result
    }

    /** 二分找最后一条 time <= position 的歌词（与网页 updateLyricsDisplay 相同） */
    fun activeIndex(lines: List<LyricsLine>, positionSec: Double): Int {
        if (lines.isEmpty()) return 0
        var lo = 0
        var hi = lines.size - 1
        var idx = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeSec <= positionSec) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return idx
    }

    /**
     * 与 [activeIndex] 的区别：**还没唱到第一句时返回 -1**。
     *
     * 很多歌的前奏很长（实测某首首句在 0:45），此时“最后一条 time <= position 的行”按定义
     * 就是第 0 行——于是界面会高亮一句**还没开始唱**的歌词，看起来就像“显示的歌词在播放进度后面”。
     * 视图层用这个函数，前奏/间奏期间不高亮任何行。
     */
    fun activeIndexOrNone(lines: List<LyricsLine>, positionSec: Double): Int {
        if (lines.isEmpty()) return -1
        if (positionSec < lines[0].timeSec) return -1
        return activeIndex(lines, positionSec)
    }

    /**
     * 当前应该显示在通知栏/状态栏的那一行歌词。
     * 有中文翻译就显示中文（手机上更好读），否则显示原文。
     */
    fun activeLineText(lines: List<LyricsLine>, positionSec: Double): String? {
        if (lines.isEmpty()) return null
        val line = lines[activeIndex(lines, positionSec)]
        return when {
            line.zh.isNotBlank() -> line.zh
            line.en.isNotBlank() -> line.en
            else -> null
        }
    }

    /** 与网页 `formatTime()` 一致：m:ss */
    fun formatTime(t: Double): String {
        if (t.isNaN() || t.isInfinite() || t < 0) return "0:00"
        val total = t.toInt()
        val m = total / 60
        val s = total % 60
        return "$m:${if (s < 10) "0$s" else "$s"}"
    }

    /** 用 SYLT（同步歌词）帧构造 LRC 文本，复用同一条解析链路 */
    fun fromSyncedEntries(entries: List<Pair<Double, String>>): String =
        entries.joinToString("\n") { (time, text) ->
            val total = time
            val m = (total / 60).toInt()
            val s = total - m * 60
            val ss = String.format(java.util.Locale.US, "%05.2f", s)
            "[%02d:%s]%s".format(java.util.Locale.US, m, ss, text)
        }
}
