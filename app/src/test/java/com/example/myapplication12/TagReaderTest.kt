package com.example.myapplication12

import com.example.myapplication12.media.TagReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * 内嵌元数据解析（对应网页里 1MB Range + jsmediatags 的封面/歌词读取）。
 * 用人工构造的 ID3v2.3 / MP4 / FLAC 字节流验证三条分支。
 */
class TagReaderTest {

    private val lrc =
        "[00:01.00]Line one\n[00:05.00]Line two\n[00:09.00]Line three\n" +
            "[00:01.00]第一句\n[00:05.00]第二句\n[00:09.00]第三句"

    private val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

    // ------------------------------------------------------------------ ID3v2.3

    @Test
    fun `id3v23 cover and lyrics are read`() {
        val bytes = id3v23(
            listOf(
                "APIC" to apicFrame(),
                "USLT" to usltFrame(lrc),
            ),
        )
        val tags = TagReader.read(bytes)
        assertNotNull(tags.cover)
        assertEquals(fakeJpeg.size, tags.cover!!.size)
        assertNotNull(tags.lyrics)
        assertTrue(tags.lyrics!!.contains("Line one"))
        assertTrue(tags.lyrics!!.contains("第一句"))
    }

    @Test
    fun `id3v23 lyrics inside TXXX are found`() {
        val bytes = id3v23(listOf("TXXX" to txxxFrame("LYRICS", lrc)))
        val tags = TagReader.read(bytes)
        assertNotNull(tags.lyrics)
        assertTrue(tags.lyrics!!.contains("Line two"))
    }

    @Test
    fun `id3v23 utf16 lyrics are decoded`() {
        val bytes = id3v23(listOf("USLT" to usltFrameUtf16(lrc)))
        val tags = TagReader.read(bytes)
        assertNotNull(tags.lyrics)
        assertTrue(tags.lyrics!!.contains("第三句"))
    }

    @Test
    fun `id3v23 without lyrics returns null lyrics`() {
        val bytes = id3v23(listOf("TIT2" to textFrame("Just a title")))
        val tags = TagReader.read(bytes)
        assertNull(tags.cover)
        assertNull(tags.lyrics)
    }

    @Test
    fun `ordinary title comment and technical user text never become plain lyrics`() {
        val bytes = id3v23(listOf(
            "TIT2" to textFrame("[12:30] A title"),
            "COMM" to usltFrame("Created with an encoder"),
            "TXXX" to txxxFrame("MusicBrainz Track Id", "4bdce414"),
            "TXXX" to txxxFrame("REPLAYGAIN_TRACK_GAIN", "+1.2 dB"),
            "TXXX" to txxxFrame("LYRICIST", "A name"),
            "TXXX" to txxxFrame("LYRICS", "纯音乐，请欣赏"),
        ))
        assertNull(TagReader.read(bytes).lyrics)
    }

    @Test
    fun `explicit karaoke fields support untimed utf8 and utf16`() {
        val plain = "无时轴第一句\n无时轴第二句"
        val utf16 = byteArrayOf(1, -1, -2) + "UNSYNCED LYRICS".toByteArray(Charsets.UTF_16LE) +
            byteArrayOf(0, 0, -1, -2) + plain.toByteArray(Charsets.UTF_16LE)
        for (frame in listOf(
            "TXXX" to txxxFrame("lyrics", plain),
            "TXXX" to utf16,
            "USLT" to usltFrameUtf16(plain),
        )) {
            assertEquals(plain, TagReader.read(id3v23(listOf(frame))).lyrics)
        }
        assertEquals(plain, TagReader.read(flac(null, plain)).lyrics)
        assertEquals(plain, TagReader.read(mp4(null, plain)).lyrics)
    }

    @Test
    fun `short timed comments and custom text outrank unsynchronized lyrics`() {
        val timed = "[00:04:500]真正的歌词"
        for (frame in listOf(
            "COMM" to usltFrame(timed),
            "COMM" to usltFrameUtf16(timed),
            "TXXX" to txxxFrame("custom", timed),
        )) {
            val bytes = id3v23(listOf("USLT" to usltFrame("纯文本歌词"), frame))
            assertEquals(timed, TagReader.read(bytes).lyrics)
        }
    }

    @Test
    fun `a timed credit or html response cannot hide the real lyrics`() {
        val bytes = id3v23(listOf(
            "USLT" to usltFrame("[00:01]作曲：甲\n[00:02]编曲：乙\n[00:03]纯音乐"),
            "TXXX" to txxxFrame("lyrics", "<html>404 Not Found</html>"),
            "TXXX" to txxxFrame("LRC", "有效歌词"),
        ))
        assertEquals("有效歌词", TagReader.read(bytes).lyrics)
    }

    // ------------------------------------------------------------------ MP4

    @Test
    fun `mp4 covr and clyr atoms are read`() {
        val bytes = mp4(
            cover = fakeJpeg,
            lyrics = lrc,
        )
        val tags = TagReader.read(bytes)
        assertNotNull(tags.cover)
        assertEquals(fakeJpeg.size, tags.cover!!.size)
        assertNotNull(tags.lyrics)
        assertTrue(tags.lyrics!!.contains("Line three"))
    }

    // ------------------------------------------------------------------ FLAC

    @Test
    fun `flac vorbis comment lyrics and picture are read`() {
        val bytes = flac(cover = fakeJpeg, lyrics = lrc)
        val tags = TagReader.read(bytes)
        assertNotNull(tags.cover)
        assertEquals(fakeJpeg.size, tags.cover!!.size)
        assertNotNull(tags.lyrics)
        assertTrue(tags.lyrics!!.contains("第二句"))
    }

    @Test
    fun `unknown container yields empty tags`() {
        val tags = TagReader.read("not an audio file at all".toByteArray())
        assertNull(tags.cover)
        assertNull(tags.lyrics)
    }

    // ------------------------------------------------------------------ builders

    private fun be32(v: Int): ByteArray = byteArrayOf(
        ((v shr 24) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte(),
    )

    private fun synchsafe(v: Int): ByteArray = byteArrayOf(
        ((v shr 21) and 0x7F).toByte(),
        ((v shr 14) and 0x7F).toByte(),
        ((v shr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte(),
    )

    private fun id3v23(frames: List<Pair<String, ByteArray>>): ByteArray {
        val body = ByteArrayOutputStream()
        frames.forEach { (id, data) ->
            body.write(id.toByteArray(Charsets.ISO_8859_1))
            body.write(be32(data.size))
            body.write(byteArrayOf(0, 0))
            body.write(data)
        }
        val payload = body.toByteArray()
        return ByteArrayOutputStream().apply {
            write("ID3".toByteArray())
            write(byteArrayOf(3, 0, 0))
            write(synchsafe(payload.size))
            write(payload)
        }.toByteArray()
    }

    private fun apicFrame(): ByteArray = ByteArrayOutputStream().apply {
        write(0) // ISO-8859-1
        write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
        write(0)
        write(3) // front cover
        write(0) // empty description
        write(fakeJpeg)
    }.toByteArray()

    private fun usltFrame(text: String): ByteArray = ByteArrayOutputStream().apply {
        write(3) // UTF-8
        write("eng".toByteArray(Charsets.ISO_8859_1))
        write(0)
        write(text.toByteArray(Charsets.UTF_8))
    }.toByteArray()

    private fun usltFrameUtf16(text: String): ByteArray = ByteArrayOutputStream().apply {
        write(1) // UTF-16 with BOM
        write("eng".toByteArray(Charsets.ISO_8859_1))
        write(0) // 描述符结束符（UTF-16 需要两个 0）
        write(0)
        write(0xFF)
        write(0xFE)
        write(text.toByteArray(Charsets.UTF_16LE))
    }.toByteArray()

    private fun txxxFrame(desc: String, value: String): ByteArray = ByteArrayOutputStream().apply {
        write(3)
        write(desc.toByteArray(Charsets.UTF_8))
        write(0)
        write(value.toByteArray(Charsets.UTF_8))
    }.toByteArray()

    private fun textFrame(text: String): ByteArray = ByteArrayOutputStream().apply {
        write(3)
        write(text.toByteArray(Charsets.UTF_8))
    }.toByteArray()

    private fun atom(name: String, payload: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(be32(8 + payload.size))
        write(name.toByteArray(Charsets.ISO_8859_1))
        write(payload)
    }.toByteArray()

    private fun mp4(cover: ByteArray?, lyrics: String?): ByteArray {
        val ilst = ByteArrayOutputStream()
        if (cover != null) {
            ilst.write(atom("\u00A9covr".let { "covr" }, atom("data", be32(13) + be32(0) + cover)))
        }
        if (lyrics != null) {
            ilst.write(atom("©lyr", atom("data", be32(1) + be32(0) + lyrics.toByteArray(Charsets.UTF_8))))
        }
        val meta = atom("meta", byteArrayOf(0, 0, 0, 0) + atom("ilst", ilst.toByteArray()))
        val udta = atom("udta", meta)
        val moov = atom("moov", udta)
        val ftyp = atom("ftyp", "M4A ".toByteArray() + be32(0) + "M4A mp42isom".toByteArray())
        return ftyp + moov
    }

    private fun flac(cover: ByteArray?, lyrics: String?): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray())

        // VORBIS_COMMENT (type 4)
        if (lyrics != null) {
            val vendor = "test".toByteArray(Charsets.UTF_8)
            val comment = "LYRICS=$lyrics".toByteArray(Charsets.UTF_8)
            val payload = ByteArrayOutputStream().apply {
                write(le32(vendor.size))
                write(vendor)
                write(le32(1))
                write(le32(comment.size))
                write(comment)
            }.toByteArray()
            out.write(blockHeader(type = 4, last = cover == null, len = payload.size))
            out.write(payload)
        }

        // PICTURE (type 6)
        if (cover != null) {
            val mime = "image/jpeg".toByteArray(Charsets.US_ASCII)
            val payload = ByteArrayOutputStream().apply {
                write(be32(3))
                write(be32(mime.size))
                write(mime)
                write(be32(0))
                write(be32(500)); write(be32(500)); write(be32(24)); write(be32(0))
                write(be32(cover.size))
                write(cover)
            }.toByteArray()
            out.write(blockHeader(type = 6, last = true, len = payload.size))
            out.write(payload)
        }
        return out.toByteArray()
    }

    private fun blockHeader(type: Int, last: Boolean, len: Int): ByteArray = byteArrayOf(
        (((if (last) 0x80 else 0) or type) and 0xFF).toByte(),
        ((len shr 16) and 0xFF).toByte(),
        ((len shr 8) and 0xFF).toByte(),
        (len and 0xFF).toByte(),
    )
}
