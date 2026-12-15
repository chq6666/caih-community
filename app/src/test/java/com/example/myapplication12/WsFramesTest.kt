package com.example.myapplication12

import com.example.myapplication12.net.WsFrames
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebSocket 帧编解码（RFC 6455）——握手 accept key 用 RFC 里的标准测试向量 */
class WsFramesTest {

    @Test
    fun `rfc6455 handshake accept key`() {
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            WsFrames.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
    }

    @Test
    fun `short text frame is masked and round trips`() {
        val payload = """{"type":"ping"}""".toByteArray()
        val mask = byteArrayOf(0x37, 0x11, 0x22, 0x33)
        val raw = WsFrames.encode(WsFrames.OP_TEXT, payload, mask)

        assertEquals(0x81, raw[0].toInt() and 0xFF) // FIN + text
        assertEquals(0x80 or payload.size, raw[1].toInt() and 0xFF) // masked + length
        assertArrayEquals(mask, raw.copyOfRange(2, 6))

        val frame = WsFrames.decode(raw)
        assertTrue(frame.fin)
        assertEquals(WsFrames.OP_TEXT, frame.opcode)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun `medium frame uses 16 bit length`() {
        val payload = ByteArray(300) { (it % 251).toByte() }
        val raw = WsFrames.encode(WsFrames.OP_TEXT, payload, byteArrayOf(1, 2, 3, 4))
        assertEquals(126, raw[1].toInt() and 0x7F)
        val frame = WsFrames.decode(raw)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun `unmasked server frame decodes`() {
        val payload = "hello".toByteArray()
        val raw = WsFrames.encode(WsFrames.OP_TEXT, payload, null)
        val frame = WsFrames.decode(raw)
        assertEquals(0x81, raw[0].toInt() and 0xFF)
        assertFalse(raw[1].toInt() and 0x80 != 0)
        assertArrayEquals(payload, frame.payload)
    }

    @Test
    fun `control frames keep opcode`() {
        val raw = WsFrames.encode(WsFrames.OP_PING, byteArrayOf(9), null)
        val frame = WsFrames.decode(raw)
        assertEquals(WsFrames.OP_PING, frame.opcode)
        assertArrayEquals(byteArrayOf(9), frame.payload)
    }
}
