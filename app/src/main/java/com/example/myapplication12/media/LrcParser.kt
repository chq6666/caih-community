package com.example.myapplication12.media

import com.example.myapplication12.core.LyricsLine

/**
 * LRC 解析，支持重复时间点、逐字标记和双语歌词。
 *
 * 酷我风格的歌词文件里，前面是英文（原词）时间轴，中间出现一次时间戳“倒退”>30s，
 * 之后是中文翻译时间轴。检测到这次倒退就把两部分配对成 {time, en, zh}。
 */
object LrcParser {

    private const val CLOCK = """([0-9]{1,3}):([0-5]?[0-9](?:[.:][0-9]+)?)"""
    private val TIMESTAMP = Regex("""\[$CLOCK]""")
    private val WORD = Regex("""<(?:$CLOCK|\d+,\d+(?:,\d+)?)>""")
    private val FIRST_WORD = Regex("""^<($CLOCK)>""")
    private val METADATA = Regex(
        """\[(?:ti|ar|al|au|by|offset|length|id|re|ve|tool|la|language|kana|total|hash|sign|ver|title|artist|album)\s*:[^\]\r\n]*]""",
        RegexOption.IGNORE_CASE,
    )
    private val WEB_PAGE = Regex(
        """<\s*(?:!doctype|html|head|body|title|script|style|div|h[1-6]|pre|iframe|p|a\s+href|\?xml)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val ERROR_RESPONSE = Regex(
        """^(?:\{\s*"|\[\s*\{|HTTP/[\d.]+\s+[45]\d\d|[45]\d\d$|Cannot (?:GET|POST) |Error\s*[:：]|请求失败|页面不存在|歌词加载失败|(?:[45]\d\d\s+)?(?:Access Denied|Bad Gateway|Internal Server Error|Forbidden|Not Found|Unauthorized|Service Unavailable|Gateway Timeout)\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val PLACEHOLDER = Regex(
        """^(?:(?:本歌曲|本首歌曲|此歌曲|该歌曲|此曲|此歌)?(?:为|是)?(?:(?:没有填词的)?纯音乐|暂无(?:滚动)?歌词|无歌词|没有歌词)(?:[，, ]*(?:请(?:您)?欣赏|欢迎(?:贡献|补充)歌词))?|instrumental|no lyrics(?: available| found)?|lyrics not found|null|undefined)[。.!！]*$""",
        RegexOption.IGNORE_CASE,
    )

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
        Regex("""^(?:歌名|歌手|演唱|专辑|词曲|作词作曲|歌词提供|翻译|title|artist|album|author|composer|lyricist|lyrics)\s*[:：]""", RegexOption.IGNORE_CASE),
        Regex("""^以下歌词翻译由"""),
    )

    private fun shouldSkip(text: String): Boolean {
        val unwrapped = text.trim('[', ']', '(', ')', '（', '）', ' ')
        return unwrapped.isBlank() || PLACEHOLDER.matches(unwrapped) ||
            ("歌词翻译由" in text && text.endsWith("提供")) ||
            SKIP_PATTERNS.any { it.containsMatchIn(unwrapped) }
    }

    private fun cleanedLines(raw: String?): Sequence<String> {
        if (raw.isNullOrBlank()) return emptySequence()
        val content = raw.replace('\u0000', '\n').trimStart { it.isWhitespace() || it == '\uFEFF' }
        if (WEB_PAGE.containsMatchIn(content) || ERROR_RESPONSE.containsMatchIn(content)) return emptySequence()
        return content.lineSequence().map {
            val line = METADATA.replace(it, "").trim { c -> c.isWhitespace() || c == '\uFEFF' }
            // Some enhanced LRC writers use the first word's clock as the line clock.
            val timed = FIRST_WORD.replace(line) { word -> "[" + word.groupValues[1] + "]" }
            WORD.replace(timed, "").trim()
        }.filter { it.isNotBlank() }
    }

    /** For known lyric fields and sidecar files only. Never turn rejected timed credits into prose. */
    fun plainText(raw: String?): String? = cleanedLines(raw)
        .filterNot { TIMESTAMP.containsMatchIn(it) || shouldSkip(it) || (it.startsWith("http", true) && "://" in it) }
        .joinToString("\n")
        .takeIf { it.isNotBlank() }

    /** 判断一段文本是否“看起来像 LRC”（≥3 个时间戳），对应网页里的 extractLrcString */
    fun looksLikeLrc(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        return TIMESTAMP.findAll(text).take(3).count() >= 3
    }

    private data class Group(val times: List<Double>, val text: String)

    private fun groups(raw: String?): Sequence<Group> = sequence {
        for (line in cleanedLines(raw)) {
            var mark = TIMESTAMP.find(line)
            var times = ArrayList<Double>()
            while (mark != null) {
                val seconds = mark.groupValues[2].replace(':', '.').toDouble()
                times.add(mark.groupValues[1].toInt() * 60 + seconds)
                val next = mark.next()
                val text = line.substring(mark.range.last + 1, next?.range?.first ?: line.length).trim()
                if (text.isNotEmpty()) {
                    // [00:01][01:00]chorus repeats one lyric, [00:01]A[00:02]B has two.
                    if (!shouldSkip(text)) yield(Group(times, text))
                    times = ArrayList()
                }
                mark = next
            }
        }
    }

    internal fun hasTimedLine(text: String): Boolean = groups(text).any()

    fun parse(lrcText: String?): List<LyricsLine> {
        val result = ArrayList<LyricsLine>()
        val originals = HashMap<Int, Int>()
        var previous = 0.0
        var translation = false
        for ((times, text) in groups(lrcText)) {
            // Only compare first stamps. Repeated chorus clocks can be minutes apart.
            if (times.first() < previous - 30) translation = true
            previous = times.first()
            for (time in times) {
                val key = Math.round(time * 100).toInt()
                // 翻译段按 10ms 分桶，允许 ±20ms 取整漂移。交错双语要求时间完全一致。
                val index = if (translation) originals[key] ?: originals[key + 1] ?: originals[key - 1]
                    ?: originals[key + 2] ?: originals[key - 2]
                else originals[key]?.takeIf { result[it].timeSec == time }
                if (index != null) {
                    val original = result[index]
                    if (text == original.en || text == original.zh) continue
                    if (original.zh.isEmpty()) {
                        result[index] = original.copy(zh = text)
                        continue
                    }
                }
                // An out-of-order stanza or unmatched translation is still a valid line.
                if (!translation) originals.putIfAbsent(key, result.size)
                result += LyricsLine(timeSec = time, en = text, zh = "")
            }
        }
        return result.sortedBy { it.timeSec }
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
            val ms = Math.round(time * 1000)
            "[%02d:%02d.%03d]%s".format(java.util.Locale.US, ms / 60000, ms / 1000 % 60, ms % 1000, text)
        }
}
