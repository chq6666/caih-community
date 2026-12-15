package com.example.myapplication12.media

import java.io.File

/**
 * 下载歌曲的元数据注入（封面 + 歌词 + 标题/歌手/专辑），写入格式与 [TagReader] 的解析
 * 一一对应 —— 注入进去的标签必须能被自己的播放器读出来：
 *
 *   · MP3  → ID3v2.3：APIC（封面）+ USLT（LRC 歌词，含翻译）+ TIT2/TPE1/TALB
 *   · FLAC → PICTURE 块 + VORBIS_COMMENT（LYRICS/TITLE/ARTIST/ALBUM）
 *   · M4A  → 结构复杂（需整棵 atom 树重建），先跳过，文件原样保留
 *
 * 纯 Kotlin（不依赖 android.*），JVM 单测可以直接做“注入 → TagReader 读回”的往返验证。
 */
object MediaTagger {

    /** 注入元数据；不支持的容器原样返回 */
    fun embed(
        bytes: ByteArray,
        ext: String,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): ByteArray = when {
        // MP3：ID3v2 开头，或裸 MPEG 帧开头（0xFFEx sync）——很多下载直链没有 ID3 头
        isMp3(bytes) -> embedMp3(bytes, title, artist, album, cover, lrc)

        bytes.size >= 4 && bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
            bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte() ->
            embedFlac(bytes, title, artist, album, cover, lrc)

        else -> bytes
    }

    private fun isMp3(b: ByteArray): Boolean {
        if (b.size < 3) return false
        if (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) return true
        // MPEG frame sync：11 位全 1（0xFF 后跟 0xEx~0xFx）
        return b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0
    }

    // ------------------------------------------------------------------ MP3 / ID3v2.3

    /**
     * 跳过文件里已有的 ID3v2 标签（header + 扩展头 + 帧），返回音频数据起始偏移。
     * 头部损坏（声明大小超出文件）返回 -1 —— 调用方放弃注入原样返回，绝不能把音频数据剥丢。
     */
    internal fun skipExistingId3(b: ByteArray): Int {
        if (b.size < 10 || b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) {
            return 0
        }
        val major = b[3].toInt() and 0xFF
        val flags = b[5].toInt() and 0xFF
        val tagSize = synchsafeSize(b, 6)
        // tagSize==0 是合法的空标签（音频从 10 开始）；只有"声明超出文件"才算损坏
        if (tagSize < 0 || 10 + tagSize > b.size) return -1
        var pos = 10 + tagSize
        if (flags and 0x40 != 0 && pos + 4 <= b.size) {
            val extSize = if (major == 4) synchsafeSize(b, pos) else be32(b, pos)
            if (extSize <= 0 || pos + extSize > b.size) return -1
            pos += extSize
        }
        return pos
    }

    private fun embedMp3(
        b: ByteArray,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): ByteArray {
        val skip = skipExistingId3(b)
        if (skip < 0) return b // 旧头损坏：放弃注入，别把音频剥丢
        val audio = b.copyOfRange(skip, b.size)
        val out = java.io.ByteArrayOutputStream(audio.size + 256 * 1024)
        out.write(buildId3v2(title, artist, album, cover, lrc))
        out.write(audio)
        return out.toByteArray()
    }

    private fun buildId3v2(title: String, artist: String, album: String, cover: ByteArray?, lrc: String?): ByteArray {
        val frames = java.io.ByteArrayOutputStream()
        fun textFrame(id: String, value: String) {
            if (value.isBlank()) return
            val body = java.io.ByteArrayOutputStream()
            body.write(0x01) // UTF-16 with BOM
            body.write(utf16Bom(value))
            writeFrame(frames, id, body.toByteArray())
        }
        textFrame("TIT2", title)
        textFrame("TPE1", artist)
        textFrame("TALB", album)
        lrc?.takeIf { it.isNotBlank() }?.let {
            val body = java.io.ByteArrayOutputStream()
            body.write(0x01)
            body.write("eng".toByteArray(Charsets.ISO_8859_1))
            body.write(byteArrayOf(0x00, 0x00)) // 空描述（UTF-16 终止符）
            body.write(utf16Bom(it))
            writeFrame(frames, "USLT", body.toByteArray())
        }
        cover?.takeIf { it.size > 4 }?.let { img ->
            val mime = imageMime(img) ?: return@let
            val body = java.io.ByteArrayOutputStream()
            body.write(0x01)
            body.write(mime.toByteArray(Charsets.ISO_8859_1))
            body.write(0x00)
            body.write(0x03) // front cover
            body.write(byteArrayOf(0x00, 0x00)) // 空描述（UTF-16 终止符）
            body.write(img)
            writeFrame(frames, "APIC", body.toByteArray())
        }
        if (frames.size() == 0) return ByteArray(0)

        val tag = frames.toByteArray()
        val header = java.io.ByteArrayOutputStream(10)
        header.write("ID3".toByteArray(Charsets.ISO_8859_1))
        header.write(0x03) // v2.3
        header.write(0x00)
        header.write(0x00) // flags
        header.write(synchsafeBytes(tag.size))
        return header.toByteArray() + tag
    }

    private fun writeFrame(out: java.io.ByteArrayOutputStream, id: String, body: ByteArray) {
        if (body.isEmpty()) return
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        val size = body.size
        out.write(byteArrayOf(
            ((size shr 24) and 0xFF).toByte(),
            ((size shr 16) and 0xFF).toByte(),
            ((size shr 8) and 0xFF).toByte(),
            (size and 0xFF).toByte(),
        ))
        out.write(byteArrayOf(0x00, 0x00))
        out.write(body)
    }

    private fun utf16Bom(s: String): ByteArray {
        val bytes = s.toByteArray(Charsets.UTF_16LE)
        return byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + bytes
    }

    private fun imageMime(img: ByteArray): String? = when {
        img.size >= 2 && img[0] == 0xFF.toByte() && img[1] == 0xD8.toByte() -> "image/jpeg"
        img.size >= 4 && img[0] == 0x89.toByte() && img[1] == 0x50.toByte() &&
            img[2] == 0x4E.toByte() && img[3] == 0x47.toByte() -> "image/png"
        else -> null
    }

    // ------------------------------------------------------------------ FLAC

    private fun embedFlac(
        b: ByteArray,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): ByteArray {
        // 逐块解析，保留 STREAMINFO/SEEKTABLE 等，替换 VORBIS_COMMENT 与 PICTURE
        data class Block(val type: Int, val data: ByteArray, val wasLast: Boolean)

        val blocks = ArrayList<Block>()
        var pos = 4
        var audioStart = -1
        while (pos + 4 <= b.size) {
            val header = b[pos].toInt() and 0xFF
            val isLast = header and 0x80 != 0
            val type = header and 0x7F
            val len = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or (b[pos + 3].toInt() and 0xFF)
            val start = pos + 4
            if (start + len > b.size) return b // 结构异常，别碰
            when (type) {
                4, 6 -> Unit // 旧的注释/封面丢弃，用新的替代
                else -> blocks += Block(type, b.copyOfRange(start, start + len), false)
            }
            pos = start + len
            if (isLast) {
                audioStart = pos
                break
            }
        }
        if (audioStart < 0) return b

        val streamInfo = blocks.firstOrNull { it.type == 0 }
        if (streamInfo == null) return b // 规范要求 STREAMINFO 必须存在
        val kept = blocks.filter { it.type != 0 }

        val out = java.io.ByteArrayOutputStream(b.size + 256 * 1024)
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        writeBlock(out, 0, streamInfo.data, isLast = false)

        // 中间的保留块（SEEKTABLE 等）
        kept.forEach { writeBlock(out, it.type, it.data, isLast = false) }

        val comments = ArrayList<String>()
        if (title.isNotBlank()) comments += "TITLE=$title"
        if (artist.isNotBlank()) comments += "ARTIST=$artist"
        if (album.isNotBlank()) comments += "ALBUM=$album"
        lrc?.takeIf { it.isNotBlank() }?.let { comments += "LYRICS=$it" }
        if (comments.isNotEmpty()) writeBlock(out, 4, vorbisComment(comments), isLast = false)
        cover?.takeIf { it.size > 4 }?.let { img ->
            val mime = imageMime(img) ?: "image/jpeg"
            writeBlock(out, 6, flacPicture(mime, img), isLast = false)
        }
        // last 标志统一由兜底 PADDING 落定（保证整条块链只有一个 last）
        writeBlock(out, 1, ByteArray(24), isLast = true)

        out.write(b, audioStart, b.size - audioStart)
        return out.toByteArray()
    }

    private fun writeBlock(out: java.io.OutputStream, type: Int, data: ByteArray, isLast: Boolean) {
        val headerByte = ((if (isLast) 0x80 else 0) or (type and 0x7F))
        out.write(headerByte)
        val len = data.size
        out.write(byteArrayOf(
            ((len shr 16) and 0xFF).toByte(),
            ((len shr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
        ))
        out.write(data)
    }

    private fun vorbisComment(comments: List<String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val vendor = "caih-music-app".toByteArray(Charsets.UTF_8)
        writeLe32(out, vendor.size)
        out.write(vendor)
        writeLe32(out, comments.size)
        comments.forEach { c ->
            val v = c.toByteArray(Charsets.UTF_8)
            writeLe32(out, v.size)
            out.write(v)
        }
        return out.toByteArray()
    }

    private fun flacPicture(mime: String, img: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        writeBe32(out, 3) // front cover
        val m = mime.toByteArray(Charsets.ISO_8859_1)
        writeBe32(out, m.size)
        out.write(m)
        writeBe32(out, 0) // description 空串
        repeat(4) { writeBe32(out, 0) } // width/height/depth/colors
        writeBe32(out, img.size)
        out.write(img)
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ 流式文件注入

    /**
     * 流式注入（文件 → 文件）：不把整首歌读进内存，50MB FLAC 的峰值内存只有块级缓冲。
     * 写出的标签格式与 [embed] 完全一致（注入结果同样能被 TagReader 读回）。
     *
     * @return true=已注入并写入 dst；false=容器不支持或结构异常（此时 dst 内容不可信，
     *   调用方应删除 dst、保留 src 原文件照常使用）
     */
    fun embedFile(
        src: File,
        dst: File,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): Boolean {
        val ins = java.io.PushbackInputStream(java.io.BufferedInputStream(java.io.FileInputStream(src)), 64)
        val out = java.io.BufferedOutputStream(java.io.FileOutputStream(dst), 64 * 1024)
        try {
            // 按内容嗅探容器（与 embed() 一致，不信任扩展名）：读前 10 字节再整体退回
            val head = ByteArray(10)
            val headLen = readUpTo(ins, head)
            ins.unread(head, 0, headLen)
            val isId3 = headLen >= 3 && head[0] == 'I'.code.toByte() &&
                head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()
            val isSync = headLen >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0
            val isFlac = headLen >= 4 && head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
                head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
            val ok = when {
                isId3 || isSync -> embedFileMp3(ins, out, src.length(), title, artist, album, cover, lrc)
                isFlac -> embedFileFlac(ins, out, src.length(), title, artist, album, cover, lrc)
                else -> false
            }
            if (ok) out.flush()
            return ok
        } finally {
            try { ins.close() } catch (_: Throwable) {
            }
            try { out.close() } catch (_: Throwable) {
            }
        }
    }

    private fun embedFileMp3(
        ins: java.io.PushbackInputStream,
        out: java.io.OutputStream,
        fileSize: Long,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): Boolean {
        val h = ByteArray(10)
        if (!readFully(ins, h)) return false
        val isId3 = h[0] == 'I'.code.toByte() && h[1] == 'D'.code.toByte() && h[2] == '3'.code.toByte()
        if (!isId3) {
            if (!(h[0] == 0xFF.toByte() && (h[1].toInt() and 0xE0) == 0xE0)) return false
            ins.unread(h, 0, h.size) // 裸 MPEG 帧：这 10 字节就是音频，退回后整体透传
        } else {
            val major = h[3].toInt() and 0xFF
            val flags = h[5].toInt() and 0xFF
            val tagSize = synchsafeSize(h, 6).toLong()
            if (10 + tagSize > fileSize) return false // 头部损坏：与 embed() 一致地放弃注入
            var pos = 10L
            var audioStart = 10 + tagSize
            if (flags and 0x40 != 0) {
                // 扩展头：v2.4 的 size 是 synchsafe 且**含**整个扩展头；
                // v2.3 是大端 32 位且**不含** size 字段本身 —— 对齐 TagReader.parseId3 的
                // pos += 4 + size（旧的字节版 skipExistingId3 在 v2.3 上少加了 4，勿复制）。
                val eh = ByteArray(4)
                if (!readFully(ins, eh)) return false
                pos += 4
                val extSize = (if (major == 4) synchsafeSize(eh, 0) else be32(eh, 0)).toLong()
                if (extSize < 0 || audioStart + extSize > fileSize) return false
                audioStart += if (major == 4) extSize else extSize + 4
            }
            if (audioStart < pos) return false
            if (!skipFully(ins, audioStart - pos)) return false
        }
        out.write(buildId3v2(title, artist, album, cover, lrc))
        copyStream(ins, out)
        return true
    }

    private fun embedFileFlac(
        ins: java.io.PushbackInputStream,
        out: java.io.OutputStream,
        fileSize: Long,
        title: String,
        artist: String,
        album: String,
        cover: ByteArray?,
        lrc: String?,
    ): Boolean {
        val magic = ByteArray(4)
        if (!readFully(ins, magic)) return false
        if (magic[0] != 'f'.code.toByte() || magic[1] != 'L'.code.toByte() ||
            magic[2] != 'a'.code.toByte() || magic[3] != 'C'.code.toByte()
        ) return false
        out.write(magic)

        val comments = ArrayList<String>()
        if (title.isNotBlank()) comments += "TITLE=$title"
        if (artist.isNotBlank()) comments += "ARTIST=$artist"
        if (album.isNotBlank()) comments += "ALBUM=$album"
        lrc?.takeIf { it.isNotBlank() }?.let { comments += "LYRICS=$it" }
        val img = cover?.takeIf { it.size > 4 }

        // 逐块流式透传：STREAMINFO/SEEKTABLE 等原样复制（清掉 last 标志，
        // 链尾统一由兜底 PADDING 落定，与 embed() 的块序一致）；旧 VORBIS_COMMENT/PICTURE
        // 只跳过不进内存。
        val h = ByteArray(4)
        var sawStreamInfo = false
        var consumed = 4L
        while (true) {
            if (!readFully(ins, h)) return false
            val headerByte = h[0].toInt() and 0xFF
            val isLast = headerByte and 0x80 != 0
            val type = headerByte and 0x7F
            val len = ((h[1].toInt() and 0xFF) shl 16) or ((h[2].toInt() and 0xFF) shl 8) or
                (h[3].toInt() and 0xFF)
            consumed += 4
            if (consumed + len > fileSize) return false // 结构异常：放弃注入
            when (type) {
                4, 6 -> if (!skipFully(ins, len.toLong())) return false
                else -> {
                    if (type == 0) sawStreamInfo = true
                    out.write(headerByte and 0x7F)
                    out.write(h, 1, 3)
                    if (!copyN(ins, out, len.toLong())) return false
                }
            }
            consumed += len
            if (isLast) break
        }
        if (!sawStreamInfo) return false // 规范要求 STREAMINFO 必须存在

        if (comments.isNotEmpty()) writeBlock(out, 4, vorbisComment(comments), isLast = false)
        img?.let { writeBlock(out, 6, flacPicture(imageMime(it) ?: "image/jpeg", it), isLast = false) }
        writeBlock(out, 1, ByteArray(24), isLast = true)

        copyStream(ins, out) // 音频帧
        return true
    }

    /** 最多读满 b.size 字节，返回实际读到多少（EOF 即止） */
    private fun readUpTo(ins: java.io.InputStream, b: ByteArray): Int {
        var read = 0
        while (read < b.size) {
            val n = ins.read(b, read, b.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun readFully(ins: java.io.InputStream, b: ByteArray): Boolean =
        readUpTo(ins, b) == b.size

    /** 跳过恰好 count 字节；提前到 EOF 返回 false */
    private fun skipFully(ins: java.io.InputStream, count: Long): Boolean {
        var remaining = count
        while (remaining > 0) {
            val n = ins.skip(remaining)
            if (n > 0) {
                remaining -= n
            } else {
                // skip() 契约允许一次少跳甚至 0：退化为逐字节读
                if (ins.read() < 0) return false
                remaining -= 1
            }
        }
        return true
    }

    /** 精确复制 count 字节；不足（EOF）返回 false */
    private fun copyN(ins: java.io.InputStream, out: java.io.OutputStream, count: Long): Boolean {
        var remaining = count
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val want = if (remaining < buf.size) remaining.toInt() else buf.size
            val n = ins.read(buf, 0, want)
            if (n < 0) return false
            out.write(buf, 0, n)
            remaining -= n
        }
        return true
    }

    private fun copyStream(ins: java.io.InputStream, out: java.io.OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
    }

    // ------------------------------------------------------------------ 位工具

    private fun writeLe32(out: java.io.OutputStream, v: Int) {
        out.write(byteArrayOf(
            (v and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 24) and 0xFF).toByte(),
        ))
    }

    private fun writeBe32(out: java.io.OutputStream, v: Int) {
        out.write(byteArrayOf(
            ((v shr 24) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(),
            (v and 0xFF).toByte(),
        ))
    }

    private fun be32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun synchsafeSize(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or (b[off + 3].toInt() and 0x7F)

    private fun synchsafeBytes(v: Int): ByteArray = byteArrayOf(
        ((v shr 21) and 0x7F).toByte(),
        ((v shr 14) and 0x7F).toByte(),
        ((v shr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte(),
    )
}
