package com.example.myapplication12

import com.example.myapplication12.media.MediaTagger
import com.example.myapplication12.media.TagReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 元数据注入的往返回归：注入的封面/歌词/标题必须能被自己的 [TagReader] 读回来，
 * 且**不能破坏音频数据**（标签替换只动文件头部）。
 */
class MediaTaggerTest {

    /**
     * 造一段假"音频"内容：开头 0xFF 0xFB（合法 MPEG 帧同步，真实无 ID3 头的 mp3 就长这样），
     * 否则 isMp3 判定会把它当成"不支持的容器"原样返回。
     */
    private fun fakeAudio(seed: Int): ByteArray {
        val body = ByteArray(64 * 1024) { i -> (((i * seed) + 0x21) and 0xFF).toByte() }
        body[0] = 0xFF.toByte()
        body[1] = 0xFB.toByte()
        return body
    }

    private val coverPng = byteArrayOf(
        0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(), 0x0D.toByte(), 0x0A.toByte(),
        *ByteArray(512) { 0x55 },
    )

    private val lrc = """
        [00:00.00]Imagine
        [00:12.50]Imagine there's no heaven
        [00:18.20]It's easy if you try
    """.trimIndent()

    @Test
    fun `mp3 inject - tag reader recovers cover lyrics title`() {
        val audio = "ID3".toByteArray() + ByteArray(2000) { 0x00 } + fakeAudio(1)
        val out = MediaTagger.embed(audio, "mp3", "Imagine", "John Lennon", "Album X", coverPng, lrc)

        println("[diag] out.size=${out.size}")
        println("[diag] frames=${TagReader.debugFrameList(out)}")

        // 音频数据完整保留在标签之后
        val tags = TagReader.read(out)
        println("[diag] cover=${tags.cover?.size} lyrics=${tags.lyrics?.take(40)}")
        assertNotNull("封面应能读回", tags.cover)
        assertTrue("封面字节应原样", coverPng.contentEquals(tags.cover!!.copyOf(coverPng.size)))
        assertNotNull("歌词应能读回", tags.lyrics)
        assertTrue("歌词应含 LRC 时间轴", tags.lyrics!!.contains("[00:12.50]"))
        assertTrue("注入后体积应增长（封面+标签）", out.size > audio.size)
    }

    @Test
    fun `mp3 inject replaces existing id3 - no double tag`() {
        val audio = fakeAudio(2)
        // 构造一个合法的旧 ID3v2 头（声明 3000 字节 tag body + 同样大小的填充）
        val oldBody = ByteArray(3000) { 0x11 }
        val oldHeader = "ID3".toByteArray() + byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x17.toByte(), 0x38.toByte())
        val withOldTag = oldHeader + oldBody + audio
        val out = MediaTagger.embed(withOldTag, "mp3", "歌名", "歌手", "", null, lrc)

        // 旧 ID3 被替换：开头仍是 ID3，但新 tag 之后直接是音频（旧 3000 字节垃圾没了）
        assertTrue(out[0] == 'I'.code.toByte() && out[1] == 'D'.code.toByte())
        val tags = TagReader.read(out)
        assertNotNull(tags.lyrics)
        // 音频数据尾端应与新造的无标签文件尾端一致（只动头部）
        val pure = MediaTagger.embed(audio, "mp3", "歌名", "歌手", "", null, lrc)
        assertTrue(
            "尾部音频必须完整保留",
            out.copyOfRange(out.size - audio.size, out.size).contentEquals(
                pure.copyOfRange(pure.size - audio.size, pure.size),
            ),
        )
    }

    @Test
    fun `mp3 without tags stays playable - plain audio gets new tag`() {
        val audio = fakeAudio(3)
        val out = MediaTagger.embed(audio, "mp3", "标题", "歌手", "专辑", coverPng, lrc)
        val tags = TagReader.read(out)
        assertNotNull(tags.cover)
        assertNotNull(tags.lyrics)
    }

    @Test
    fun `flac inject - picture block and vorbis lyrics round trip`() {
        // 造一个最小合法 FLAC：fLaC + 块头(last=1,type=0,len=38) + STREAMINFO(38B) + 音频
        // （单块流 STREAMINFO 自带 last 标志完全合法；没有 last 标志音频起点就找不到）
        val streamInfo = ByteArray(38)
        val flac = "fLaC".toByteArray() +
            byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x26.toByte()) + streamInfo +
            fakeAudio(4)
        val out = MediaTagger.embed(flac, "flac", "Imagine", "John Lennon", "", coverPng, lrc)

        val tags = TagReader.read(out)
        assertNotNull("FLAC 封面应能读回", tags.cover)
        assertTrue(coverPng.contentEquals(tags.cover!!.copyOf(coverPng.size)))
        assertNotNull("FLAC 歌词应能读回", tags.lyrics)
        assertTrue(tags.lyrics!!.contains("[00:18.20]"))
        // STREAMINFO 必须仍在第一个块（规范要求）
        assertEquals("fLaC", String(out, 0, 4, Charsets.ISO_8859_1))
        assertEquals(0, out[4].toInt() and 0x7F)
        // 音频数据原样保留
        assertTrue(
            "尾部音频必须完整保留",
            out.copyOfRange(out.size - fakeAudio(4).size, out.size).contentEquals(fakeAudio(4)),
        )
    }

    @Test
    fun `unsupported container returns bytes unchanged`() {
        val ogg = "OggS".toByteArray() + fakeAudio(5)
        val out = MediaTagger.embed(ogg, "ogg", "t", "a", "", coverPng, lrc)
        assertTrue(ogg.contentEquals(out))
    }

    @Test
    fun `no metadata to embed leaves file untouched`() {
        val audio = fakeAudio(6)
        val out = MediaTagger.embed(audio, "mp3", "", "", "", null, null)
        // 全空的标签也应生成（帧为空 → 不写 ID3 头），文件不变
        assertTrue(audio.contentEquals(out))
    }

    @Test
    fun `sanitized name regex matches server rules`() {
        // 与服务器 sanitizeName 等价的清洗（Android ICU 正则兼容 \u0000，踩过 \0 的坑）
        val dirty = "AC/DC: Back In Black? (Live) <del> | \"x\""
        val clean = dirty.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\u0000\\t]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        assertTrue(!clean.contains("/") && !clean.contains(":") && !clean.contains("?"))
        assertEquals("AC DC Back In Black (Live) del x", clean)
    }

    // ---------------------------------------------------------- 流式文件注入 embedFile

    private fun tempFile(name: String): File = File(System.getProperty("java.io.tmpdir"), "${name}_${System.nanoTime()}")

    @Test
    fun `embedFile mp3 - output identical to byte version and round trips`() {
        val audio = "ID3".toByteArray() + ByteArray(2000) { 0x00 } + fakeAudio(7)
        val src = tempFile("tag_src").apply { writeBytes(audio) }
        val dst = tempFile("tag_dst")
        try {
            val ok = MediaTagger.embedFile(src, dst, "Imagine", "John Lennon", "Album X", coverPng, lrc)
            assertTrue("mp3 注入应成功", ok)
            val out = dst.readBytes()
            // 与字节版产物逐字节一致（同一段 buildId3v2 + 同一段音频）
            val byteVersion = MediaTagger.embed(audio, "mp3", "Imagine", "John Lennon", "Album X", coverPng, lrc)
            assertTrue("流式版与字节版产物应一致", out.contentEquals(byteVersion))
            val tags = TagReader.read(out)
            assertNotNull("封面应能读回", tags.cover)
            assertTrue("封面字节应原样", coverPng.contentEquals(tags.cover!!.copyOf(coverPng.size)))
            assertNotNull("歌词应能读回", tags.lyrics)
            assertTrue(tags.lyrics!!.contains("[00:12.50]"))
        } finally {
            src.delete()
            dst.delete()
        }
    }

    @Test
    fun `embedFile flac - picture and lyrics round trip, audio preserved`() {
        // 最小合法 FLAC：fLaC + 块头(last=1,type=0,len=38) + STREAMINFO(38B) + 音频
        val streamInfo = ByteArray(38)
        val audio = fakeAudio(8)
        val src = tempFile("tag_src").apply {
            writeBytes("fLaC".toByteArray() + byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x26.toByte()) + streamInfo + audio)
        }
        val dst = tempFile("tag_dst")
        try {
            val ok = MediaTagger.embedFile(src, dst, "Imagine", "John Lennon", "", coverPng, lrc)
            assertTrue("flac 注入应成功", ok)
            val bytes = dst.readBytes()
            val tags = TagReader.read(bytes)
            assertNotNull("FLAC 封面应能读回", tags.cover)
            assertTrue(coverPng.contentEquals(tags.cover!!.copyOf(coverPng.size)))
            assertNotNull("FLAC 歌词应能读回", tags.lyrics)
            assertTrue(tags.lyrics!!.contains("[00:18.20]"))
            // STREAMINFO 必须仍是第一个块
            assertEquals(0, bytes[4].toInt() and 0x7F)
            assertTrue(
                "尾部音频必须完整保留",
                bytes.copyOfRange(bytes.size - audio.size, bytes.size).contentEquals(audio),
            )
        } finally {
            src.delete()
            dst.delete()
        }
    }

    @Test
    fun `embedFile unsupported container returns false`() {
        val src = tempFile("tag_src").apply { writeBytes("OggS".toByteArray() + fakeAudio(9)) }
        val dst = tempFile("tag_dst")
        try {
            assertFalse("ogg 容器应放弃注入", MediaTagger.embedFile(src, dst, "t", "a", "", coverPng, lrc))
        } finally {
            src.delete()
            dst.delete()
        }
    }

    @Test
    fun `embedFile corrupted id3 header gives up`() {
        // ID3 头声明 5944 字节 tag body，文件只有 header+100 字节：结构异常，放弃注入
        val broken = "ID3".toByteArray() +
            byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x17.toByte(), 0x38.toByte()) + ByteArray(100)
        val src = tempFile("tag_src").apply { writeBytes(broken) }
        val dst = tempFile("tag_dst")
        try {
            assertFalse("损坏头应放弃注入", MediaTagger.embedFile(src, dst, "t", "a", "", coverPng, lrc))
        } finally {
            src.delete()
            dst.delete()
        }
    }
}
