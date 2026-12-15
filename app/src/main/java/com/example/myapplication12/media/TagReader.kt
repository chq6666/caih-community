package com.example.myapplication12.media

import com.example.myapplication12.core.AudioTags
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 内嵌元数据读取：封面 + 歌词。
 *
 * 网页端用一个 1MB 的 Range 请求 + jsmediatags 同时拿到封面和歌词；
 * Android 侧不引第三方库，这里自己实现同样的三种容器：
 *   · MP3  → ID3v2（APIC 封面 / USLT·SYLT·TXXX·COMM 歌词）
 *   · M4A  → MP4 atom（covr / ©lyr）
 *   · FLAC → 元数据块（PICTURE / VORBIS_COMMENT 里的 LYRICS）
 *
 * 全部是纯 Kotlin（不依赖 android.*），可以在 JVM 单元测试里直接跑。
 */
object TagReader {

    fun read(bytes: ByteArray): AudioTags = try {
        when {
            startsWith(bytes, "ID3") -> readId3v2(bytes)
            startsWith(bytes, "fLaC") -> readFlac(bytes)
            looksLikeMp4(bytes) -> readMp4(bytes)
            else -> AudioTags(null, null)
        }
    } catch (_: Throwable) {
        AudioTags(null, null)
    }

    // ------------------------------------------------------------------ 诊断

    /**
     * 列出 ID3v2 帧（诊断用）：`ID3v2.4, 帧: USLT size=1234 flags=0x0001 …`
     * 用来确认“歌词明明在文件里却读不到”时，是不是帧结构没按预期解析。
     */
    fun debugFrameList(b: ByteArray): String {
        if (!startsWith(b, "ID3") || b.size < 10) return "非 ID3v2"
        val major = b[3].toInt() and 0xFF
        val flags = b[5].toInt() and 0xFF
        val tagSize = synchsafe(b, 6)
        var pos = 10
        val end = minOf(b.size, 10 + tagSize)
        if (flags and 0x40 != 0) {
            if (major == 4) pos += synchsafe(b, pos) else pos += 4 + be32(b, pos)
        }
        val out = StringBuilder("ID3v2.$major flags=0x%02x size=$tagSize 帧: ".format(flags))
        var count = 0
        while (pos + (if (major == 2) 6 else 10) <= end && count < 40) {
            val id: String
            val size: Int
            val frameFlags: Int
            val headerLen: Int
            if (major == 2) {
                id = String(b, pos, 3, Charsets.ISO_8859_1)
                size = ((b[pos + 3].toInt() and 0xFF) shl 16) or ((b[pos + 4].toInt() and 0xFF) shl 8) or
                    (b[pos + 5].toInt() and 0xFF)
                frameFlags = 0
                headerLen = 6
            } else {
                id = String(b, pos, 4, Charsets.ISO_8859_1)
                size = if (major == 4) synchsafe(b, pos + 4) else be32(b, pos + 4)
                frameFlags = ((b[pos + 8].toInt() and 0xFF) shl 8) or (b[pos + 9].toInt() and 0xFF)
                headerLen = 10
            }
            if (id[0] == '\u0000' || size <= 0) break
            out.append(id.trim()).append("(size=").append(size)
            if (frameFlags != 0) out.append(",flags=0x%02x".format(frameFlags))
            out.append(") ")
            pos += headerLen + size
            count++
        }
        return out.toString()
    }

    // ------------------------------------------------------------------ 通用

    private fun startsWith(b: ByteArray, s: String): Boolean {
        if (b.size < s.length) return false
        for (i in s.indices) if (b[i] != s[i].code.toByte()) return false
        return true
    }

    private fun looksLikeMp4(b: ByteArray): Boolean {
        if (b.size < 12) return false
        // [size:4][ 'ftyp' ][brand...]
        return b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
    }

    private fun be32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun be32Long(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun le32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF)) or ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or ((b[off + 3].toLong() and 0xFF) shl 24)

    /** synchsafe：每字节只用低 7 位（ID3v2 大小字段） */
    private fun synchsafe(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun strictDecode(bytes: ByteArray, off: Int, len: Int, charset: Charset): String? = try {
        val dec = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        dec.decode(ByteBuffer.wrap(bytes, off, len)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /**
     * 标签里的文本编码 byte 常常不准（写 0=ISO-8859-1 实际是 GBK 或 UTF-8），
     * 这里做一次“严格 UTF-8 → GBK → Latin-1”的降级尝试。
     */
    private fun smartDecode(bytes: ByteArray, off: Int, len: Int): String {
        if (len <= 0) return ""
        var ascii = true
        for (i in off until off + len) if (bytes[i].toInt() < 0) {
            ascii = false
            break
        }
        if (ascii) return String(bytes, off, len, Charsets.ISO_8859_1)
        strictDecode(bytes, off, len, Charsets.UTF_8)?.let { return it }
        strictDecode(bytes, off, len, Charset.forName("GBK"))?.let { return it }
        return String(bytes, off, len, Charsets.ISO_8859_1)
    }

    private fun decodeByEncoding(bytes: ByteArray, off: Int, len: Int, enc: Int): String = when (enc) {
        0 -> smartDecode(bytes, off, len)
        1 -> { // UTF-16 带 BOM
            if (len >= 2 && bytes[off] == 0xFF.toByte() && bytes[off + 1] == 0xFE.toByte())
                String(bytes, off + 2, len - 2, Charsets.UTF_16LE)
            else if (len >= 2 && bytes[off] == 0xFE.toByte() && bytes[off + 1] == 0xFF.toByte())
                String(bytes, off + 2, len - 2, Charsets.UTF_16BE)
            else String(bytes, off, len, Charsets.UTF_16LE)
        }
        2 -> String(bytes, off, len, Charsets.UTF_16BE)
        else -> String(bytes, off, len, Charsets.UTF_8)
    }

    /** 找到字符串结束位置（包含结束符），UTF-16 时按 2 字节对齐找 00 00 */
    private fun afterTerminator(bytes: ByteArray, start: Int, end: Int, enc: Int): Int {
        var i = start
        if (enc == 1 || enc == 2) {
            while (i + 1 < end) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) return i + 2
                // 容错：有些写入器对 UTF-16 也只写一个 0x00 结束符，后面紧跟 BOM
                if (bytes[i] == 0.toByte() &&
                    (bytes[i + 1] == 0xFF.toByte() || bytes[i + 1] == 0xFE.toByte())
                ) {
                    return i + 1
                }
                i += 2
            }
            return end
        }
        while (i < end) {
            if (bytes[i] == 0.toByte()) return i + 1
            i++
        }
        return end
    }

    // ------------------------------------------------------------------ ID3v2

    private class TextCandidate(val kind: Int, val text: String, val explicit: Boolean = true)

    private val lyricFields = setOf(
        "LYRICS", "LYRIC", "LRC", "LYRICSTEXT", "UNSLYRIC", "UNSYNCEDLYRICS", "SYNCEDLYRICS",
        "UNSYNCHRONISEDLYRICS", "UNSYNCHRONIZEDLYRICS", "SYNCHRONISEDLYRICS", "SYNCHRONIZEDLYRICS",
        "歌词", "歌詞", "同步歌词", "滚动歌词", "内嵌歌词",
    )

    private fun lyricField(name: String): Boolean =
        name.uppercase().filterNot { it.isWhitespace() || it == '_' || it == '-' || it == '\uFEFF' } in lyricFields

    private fun readId3v2(b: ByteArray): AudioTags {
        if (b.size < 10) return AudioTags(null, null)
        val major = b[3].toInt() and 0xFF
        val flags = b[5].toInt() and 0xFF
        val tagSize = synchsafe(b, 6)
        var pos = 10
        val end = minOf(b.size, 10 + tagSize)

        // 扩展头
        if (flags and 0x40 != 0) {
            if (major == 4) pos += synchsafe(b, pos)
            else pos += 4 + be32(b, pos)
        }
        if (pos >= end) return AudioTags(null, null)

        var cover: ByteArray? = null
        val candidates = ArrayList<TextCandidate>()

        while (pos + (if (major == 2) 6 else 10) <= end) {
            val id: String
            val size: Int
            val headerLen: Int
            if (major == 2) {
                id = String(b, pos, 3, Charsets.ISO_8859_1)
                size = ((b[pos + 3].toInt() and 0xFF) shl 16) or ((b[pos + 4].toInt() and 0xFF) shl 8) or
                    (b[pos + 5].toInt() and 0xFF)
                headerLen = 6
            } else {
                id = String(b, pos, 4, Charsets.ISO_8859_1)
                size = if (major == 4) synchsafe(b, pos + 4) else be32(b, pos + 4)
                headerLen = 10
            }
            if (id[0] == '\u0000' || size <= 0) break
            val dataStart = pos + headerLen
            val dataEnd = minOf(end, dataStart + size)
            if (dataStart >= dataEnd) break
            if (size < 0) break

            when {
                id == "APIC" || id == "PIC" -> if (cover == null) {
                    cover = parseApic(b, dataStart, dataEnd, v22 = major == 2)
                }

                id == "USLT" || id == "ULT" -> {
                    val text = parseUslt(b, dataStart, dataEnd)
                    if (!text.isNullOrBlank()) candidates += TextCandidate(0, text)
                }

                id == "SYLT" || id == "SLT" -> {
                    val text = parseSylt(b, dataStart, dataEnd)
                    if (!text.isNullOrBlank()) candidates += TextCandidate(1, text)
                }

                id == "TXXX" || id == "TXX" || id == "COMM" || id == "COM" -> {
                    describedText(b, dataStart, dataEnd, comment = id.startsWith("C"))?.let { candidates += it }
                }

                id.startsWith("T") -> {
                    val text = decodeTextFrame(b, dataStart, dataEnd)
                    if (LrcParser.looksLikeLrc(text)) candidates += TextCandidate(4, text, explicit = false)
                }
            }
            pos = dataStart + size
        }

        val lyrics = pickLyrics(candidates)
        return AudioTags(cover, lyrics)
    }

    private fun decodeTextFrame(b: ByteArray, start: Int, end: Int): String {
        if (start >= end) return ""
        val enc = b[start].toInt() and 0xFF
        return decodeByEncoding(b, start + 1, end - start - 1, enc)
    }

    private fun describedText(b: ByteArray, start: Int, end: Int, comment: Boolean): TextCandidate? {
        // COMM has a three-byte language code before its description. TXXX has none.
        val descStart = start + if (comment) 4 else 1
        if (descStart >= end) return null
        val enc = b[start].toInt() and 0xFF
        val valueStart = afterTerminator(b, descStart, end, enc)
        val kind = if (comment) 3 else 2
        if (valueStart >= end) {
            val text = decodeByEncoding(b, descStart, end - descStart, enc).trimEnd('\u0000')
            return TextCandidate(kind, text, explicit = false)
        }
        val terminator = if (enc == 1 || enc == 2) 2 else 1
        val desc = decodeByEncoding(b, descStart, maxOf(0, valueStart - descStart - terminator), enc)
        val text = decodeByEncoding(b, valueStart, end - valueStart, enc)
        return TextCandidate(kind, text, explicit = lyricField(desc))
    }

    private fun parseUslt(b: ByteArray, start: Int, end: Int): String? {
        if (start + 4 > end) return null
        val enc = b[start].toInt() and 0xFF
        val textStart = afterTerminator(b, start + 4, end, enc) // 1 字节编码 + 3 字节语言 + 描述
        return decodeByEncoding(b, textStart, end - textStart, enc)
    }

    private fun parseSylt(b: ByteArray, start: Int, end: Int): String? {
        if (start + 6 > end) return null
        val enc = b[start].toInt() and 0xFF
        val timestampFormat = b[start + 4].toInt() and 0xFF
        var p = afterTerminator(b, start + 6, end, enc)
        if (timestampFormat != 2) return null // 只处理毫秒时间戳（1 = MPEG 帧）
        val entries = ArrayList<Pair<Double, String>>()
        while (p < end) {
            val textEnd = afterTerminator(b, p, end, enc)
            val terminator = if (enc == 1 || enc == 2) 2 else 1
            val textLen = maxOf(0, textEnd - terminator - p)
            val text = decodeByEncoding(b, p, textLen, enc).trim()
            if (textEnd + 4 > end) break
            val ms = be32(b, textEnd)
            if (text.isNotEmpty()) entries += (ms / 1000.0) to text
            p = textEnd + 4
        }
        if (entries.isEmpty()) return null
        return LrcParser.fromSyncedEntries(entries)
    }

    private fun parseApic(b: ByteArray, start: Int, end: Int, v22: Boolean): ByteArray? {
        if (start >= end) return null
        val enc = b[start].toInt() and 0xFF
        var p = start + 1
        if (v22) {
            p += 3 // 3 字节图片格式（'JPG'/'PNG'）
        } else {
            while (p < end && b[p] != 0.toByte()) p++ // mime，latin1 结尾 0
            p++
        }
        if (p >= end) return null
        p++ // picture type
        p = afterTerminator(b, p, end, enc) // description
        if (p >= end) return null
        return b.copyOfRange(p, end)
    }

    /**
     * 优先选能解析出有效时间行的歌词。无时间轴时只相信明确的歌词字段，
     * 普通注释、编码器名称、音量增益等 TXXX 文本不参与纯文本回退。
     */
    private fun pickLyrics(candidates: List<TextCandidate>): String? {
        var plain: String? = null
        for (candidate in candidates.sortedBy { it.kind }) {
            if (LrcParser.hasTimedLine(candidate.text)) return candidate.text
            if (plain == null && candidate.explicit) plain = LrcParser.plainText(candidate.text)
        }
        return plain
    }

    // ------------------------------------------------------------------ MP4

    private fun readMp4(b: ByteArray): AudioTags {
        val ilst = findAtom(b, 0, b.size, "ilst", 0) ?: return AudioTags(null, null)
        var cover: ByteArray? = null
        val texts = ArrayList<TextCandidate>()

        var p = ilst.first
        while (p + 8 <= ilst.second) {
            val size = atomSize(b, p, ilst.second) ?: break
            if (size < 8) break
            val nameOff = p + 4
            val nameLen = if (b[p + 4] == 0xA9.toByte()) 4 else 4
            val isLyr = b[nameOff] == 0xA9.toByte() && b[nameOff + 1] == 'l'.code.toByte() &&
                b[nameOff + 2] == 'y'.code.toByte() && b[nameOff + 3] == 'r'.code.toByte()
            val isCovr = b[nameOff] == 'c'.code.toByte() && b[nameOff + 1] == 'o'.code.toByte() &&
                b[nameOff + 2] == 'v'.code.toByte() && b[nameOff + 3] == 'r'.code.toByte()
            if (nameLen == 4 && (isLyr || isCovr)) {
                val itemStart = p + 8
                val itemEnd = minOf(p + size, ilst.second)
                // 一个 item 里可能包含多个 data 子 atom
                var q = itemStart
                while (q + 8 <= itemEnd) {
                    val dSize = atomSize(b, q, itemEnd) ?: break
                    if (dSize < 8) break
                    if (String(b, q + 4, 4, Charsets.ISO_8859_1) == "data") {
                        val payloadStart = q + 16 // size+name+type(4)+locale(4)
                        val payloadEnd = minOf(q + dSize, itemEnd)
                        if (payloadStart < payloadEnd) {
                            if (isCovr && cover == null) cover = b.copyOfRange(payloadStart, payloadEnd)
                            if (isLyr) {
                                val encoding = if (be32(b, q + 8) == 2) Charsets.UTF_16 else Charsets.UTF_8
                                texts += TextCandidate(0, String(b, payloadStart, payloadEnd - payloadStart, encoding))
                            }
                        }
                    }
                    q += dSize
                }
            }
            p += size
        }

        return AudioTags(cover, pickLyrics(texts))
    }

    private fun atomSize(b: ByteArray, off: Int, limit: Int): Int? {
        if (off + 8 > limit) return null
        val size = be32(b, off)
        if (size == 1) {
            if (off + 16 > limit) return null
            val big = be32Long(b, off + 8)
            if (big <= 0 || big > Int.MAX_VALUE) return null
            return big.toInt()
        }
        if (size == 0) return limit - off
        if (size < 8) return null
        return size
    }

    /** 深度优先找名为 [name] 的容器 atom，返回其子节点区间 */
    private fun findAtom(b: ByteArray, start: Int, end: Int, name: String, depth: Int): Pair<Int, Int>? {
        if (depth > 8) return null
        var p = start
        while (p + 8 <= end) {
            val size = atomSize(b, p, end) ?: return null
            if (size < 8 || p + size > end) return null
            val header = if (be32(b, p) == 1) 16 else 8
            val atomName = String(b, p + 4, 4, Charsets.ISO_8859_1)
            val childrenStart = p + header + if (atomName == "meta") 4 else 0
            val childrenEnd = p + size
            if (atomName == name) return childrenStart to childrenEnd
            if (isContainer(atomName) && childrenStart < childrenEnd) {
                val found = findAtom(b, childrenStart, childrenEnd, name, depth + 1)
                if (found != null) return found
            }
            p += size
        }
        return null
    }

    private fun isContainer(name: String): Boolean = name in setOf(
        "moov", "trak", "mdia", "minf", "stbl", "udta", "meta", "ilst", "edts", "dinf", "mvex",
    )

    // ------------------------------------------------------------------ FLAC

    private fun readFlac(b: ByteArray): AudioTags {
        var pos = 4
        var cover: ByteArray? = null
        val texts = ArrayList<TextCandidate>()

        while (pos + 4 <= b.size) {
            val header = b[pos].toInt() and 0xFF
            val isLast = header and 0x80 != 0
            val type = header and 0x7F
            val len = ((b[pos + 1].toInt() and 0xFF) shl 16) or ((b[pos + 2].toInt() and 0xFF) shl 8) or
                (b[pos + 3].toInt() and 0xFF)
            val start = pos + 4
            val end = minOf(b.size, start + len)
            if (start >= end) break

            when (type) {
                4 -> { // VORBIS_COMMENT
                    val vendorLen = le32(b, start).toInt()
                    var p = start + 4 + vendorLen
                    if (p + 4 <= end) {
                        val count = le32(b, p).toInt()
                        p += 4
                        var n = 0
                        while (n < count && p + 4 <= end) {
                            val vlen = le32(b, p).toInt()
                            p += 4
                            if (vlen < 0 || p + vlen > end) break
                            val kv = String(b, p, vlen, Charsets.UTF_8)
                            val eq = kv.indexOf('=')
                            if (eq > 0) {
                                val key = kv.substring(0, eq)
                                if (lyricField(key)) texts += TextCandidate(0, kv.substring(eq + 1))
                                else if (key.equals("COMMENT", true)) {
                                    texts += TextCandidate(1, kv.substring(eq + 1), explicit = false)
                                }
                            }
                            p += vlen
                            n++
                        }
                    }
                }

                6 -> { // PICTURE（FLAC 元数据块是网络字节序，即大端）
                    val mimeLen = be32(b, start + 4)
                    var p = start + 8 + mimeLen
                    if (p + 4 <= end) {
                        val descLen = be32(b, p)
                        p += 4 + descLen
                        if (p + 20 <= end) {
                            val dataLen = be32(b, p + 16)
                            p += 20
                            if (dataLen > 0 && p + dataLen <= end && cover == null) {
                                cover = b.copyOfRange(p, p + dataLen)
                            }
                        }
                    }
                }
            }

            pos = start + len
            if (isLast) break
        }

        return AudioTags(cover, pickLyrics(texts))
    }
}
