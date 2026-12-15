package com.example.myapplication12.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random

/**
 * 一个够用的 RFC 6455 WebSocket 客户端（纯 java.net 实现，不引 OkHttp/okio）。
 *
 * 服务端是 server.js 里的 `ws`：同一个 `/listen` 路径上跑 JSON 文本帧，
 * 每 30 秒发一次 ping，需要我们回 pong，否则连接会被服务端 terminate。
 */
class WebSocketClient(
    private val url: String,
    /**
     * 回调。允许替换：上层需要在回调里引用“自己这个连接实例”，
     * 用共享字段会导致“旧连接的回调通过新连接发消息”这类竞态。
     */
    var listener: Listener,
) {

    interface Listener {
        fun onOpen()
        fun onText(text: String)
        fun onClosed(code: Int, reason: String)
        fun onFailure(error: Throwable)
    }

    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readerThread: Thread? = null
    private val writeLock = Any()

    /**
     * 专用写线程：主线程发起的写操作（状态推送、关闭旧连接）都丢到这里，
     * 死链写入的阻塞只影响这条守护线程，不会卡 UI。
     */
    private val writeExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "ws-writer").apply { isDaemon = true }
        }

    @Volatile
    var isOpen: Boolean = false
        private set

    /** 最近一次发送失败的原因（上层要显示给用户，不能只返回 false） */
    @Volatile
    var sendError: String? = null
        private set

    @Volatile
    private var closedNotified = false

    fun connect() {
        try {
            val uri = parseUrl(url)
            val transport = Socket()
            socket = transport
            if (stopped) { transport.close(); return }
            transport.tcpNoDelay = true
            transport.connect(InetSocketAddress(uri.host, uri.port), CONNECT_TIMEOUT_MS)
            transport.soTimeout = HANDSHAKE_TIMEOUT_MS
            val s = if (uri.secure) {
                val factory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
                val tls = factory.createSocket(transport, uri.host, uri.port, true) as javax.net.ssl.SSLSocket
                socket = tls
                tls.soTimeout = HANDSHAKE_TIMEOUT_MS
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                tls
            } else transport
            output = s.getOutputStream()
            val input = BufferedInputStream(s.getInputStream())

            try {
                handshake(s, input, uri)
            } catch (t: java.net.SocketTimeoutException) {
                throw java.io.IOException(
                    "握手超时：${HANDSHAKE_TIMEOUT_MS / 1000} 秒内没有收到服务器响应",
                    t,
                )
            }

            // 进入帧循环：服务端每 30s 发一次 ping，所以超过 READ_TIMEOUT_MS 没动静就是死链
            s.soTimeout = READ_TIMEOUT_MS
            if (stopped) { s.close(); return }
            isOpen = true
            listener.onOpen()

            readerThread = Thread({ readLoop(input) }, "ws-reader").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            cleanup()
            listener.onFailure(t)
        }
    }

    fun send(text: String): Boolean {
        val out = output
        if (out == null) {
            sendError = "输出流为空（连接未就绪）"
            return false
        }
        if (!isOpen) {
            sendError = "连接已关闭"
            return false
        }
        return try {
            val frame = WsFrames.encode(WsFrames.OP_TEXT, text.toByteArray(Charsets.UTF_8), randomMaskKey())
            synchronized(writeLock) {
                out.write(frame)
                out.flush()
            }
            sendError = null
            true
        } catch (t: Throwable) {
            sendError = "${t.javaClass.simpleName}: ${t.message}"
            false
        }
    }

    /**
     * 异步发送：丢到专用写线程，**绝不阻塞调用方线程**。
     *
     * 推送播放状态（一起听）经常由主线程发起，而 TCP 写在链路半开（WiFi↔流量切换、
     * 息屏断网）时会一直阻塞到内核重传超时才报错 —— 直接在主线程 send 就把 UI 卡死，
     * 表现就是“一起听用着用着整个 APP 没反应”。写线程是一条独享的守护线程，
     * 与同步 [send] 共用同一把写锁，顺序有保证。
     *
     * @param onResult 在写线程上回调（要碰 UI 状态请自行 post）
     */
    fun sendAsync(text: String, onResult: ((Boolean) -> Unit)? = null) {
        if (!enqueue {
            val ok = send(text)
            onResult?.invoke(ok)
        }) {
            onResult?.invoke(false)
        }
    }

    /**
     * 异步关闭：close 里会写 CLOSE 帧，同样可能阻塞，一律丢到写线程。
     * 回调（onClosed）在写线程上触发，上层自行切线程。
     */
    fun closeAsync(code: Int = 1000, reason: String = "") {
        enqueue {
            try {
                close(code, reason)
            } catch (_: Throwable) {
            }
        }
    }

    fun close(code: Int = 1000, reason: String = "") {
        val wasOpen = isOpen
        isOpen = false
        try {
            if (wasOpen) {
                val payload = ByteArrayOutputStream().apply {
                    write((code shr 8) and 0xFF)
                    write(code and 0xFF)
                    write(reason.toByteArray(Charsets.UTF_8))
                }.toByteArray()
                val out = output
                if (out != null) {
                    val frame = WsFrames.encode(WsFrames.OP_CLOSE, payload, randomMaskKey())
                    synchronized(writeLock) {
                        out.write(frame)
                        out.flush()
                    }
                }
            }
        } catch (_: Throwable) {
        }
        cleanup()
        notifyClosed(code, reason)
    }

    // --------------------------------------------------------------- internals

    private fun handshake(s: Socket, input: InputStream, uri: WsUri) {
        val keyBytes = ByteArray(16).also { Random().nextBytes(it) }
        val key = Base64Codec.encode(keyBytes)

        val request = buildString {
            append("GET ").append(uri.path).append(" HTTP/1.1\r\n")
            append("Host: ").append(uri.authority).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(key).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }
        s.getOutputStream().apply {
            write(request.toByteArray(Charsets.ISO_8859_1))
            flush()
        }

        // 逐字节读到空行，剩下的字节留在 BufferedInputStream 里给帧解析
        val header = ByteArrayOutputStream()
        var state = 0
        while (state < 4) {
            val b = input.read()
            if (b < 0) throw EOFException("握手被关闭")
            header.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                else -> 0
            }
        }
        val text = header.toString("ISO-8859-1")
        val statusLine = text.lineSequence().firstOrNull() ?: ""
        if (!statusLine.contains("101")) {
            throw IllegalStateException("WebSocket 握手失败: $statusLine")
        }
        val expected = WsFrames.acceptKey(key)
        if (!text.contains(expected, ignoreCase = true)) {
            throw IllegalStateException("Sec-WebSocket-Accept 校验失败")
        }
    }

    private fun readLoop(input: InputStream) {
        try {
            while (isOpen) {
                val frame = readFrame(input)
                handleFrame(frame)
            }
        } catch (t: Throwable) {
            if (isOpen) {
                cleanup()
                listener.onFailure(t)
            }
        } finally {
            notifyClosed(1006, "closed")
        }
    }

    private fun readFrame(input: InputStream): WsFrames.Frame {
        val head = readFully(input, 2)
        val b1 = head[1].toInt() and 0xFF
        val len7 = b1 and 0x7F
        val masked = b1 and 0x80 != 0

        val extLen = when (len7) {
            126 -> 2
            127 -> 8
            else -> 0
        }
        val ext = if (extLen > 0) readFully(input, extLen) else ByteArray(0)
        val len: Long = when (len7) {
            126 -> (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
            127 -> {
                var v = 0L
                for (i in 0 until 8) v = (v shl 8) or (ext[i].toLong() and 0xFF)
                v
            }

            else -> len7.toLong()
        }
        if (len < 0 || len > MAX_FRAME_BYTES) throw IllegalStateException("帧过大: $len")

        val maskKey = if (masked) readFully(input, 4) else ByteArray(0)
        val payload = readFully(input, len.toInt())
        return WsFrames.decode(head + ext + maskKey + payload)
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException("连接已关闭")
            off += r
        }
        return buf
    }

    private var fragmentOpcode = -1
    private var fragments = ByteArrayOutputStream()

    private fun handleFrame(frame: WsFrames.Frame) {
        when (frame.opcode) {
            WsFrames.OP_PING -> sendControl(WsFrames.OP_PONG, frame.payload)
            WsFrames.OP_PONG -> Unit
            WsFrames.OP_CLOSE -> {
                val code = if (frame.payload.size >= 2) {
                    ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
                } else 1000
                // 回显同样走写线程；本端随后的 cleanup() 若已关 socket 导致写入失败，
                // 吞掉即可 —— 对端已主动关闭，回显只是礼节，不能反过来阻塞 readLoop。
                sendControl(WsFrames.OP_CLOSE, frame.payload)
                isOpen = false
                cleanup()
                notifyClosed(code, "")
            }

            WsFrames.OP_TEXT, WsFrames.OP_BINARY -> {
                if (frame.fin) {
                    emit(frame.opcode, frame.payload)
                } else {
                    fragmentOpcode = frame.opcode
                    fragments = ByteArrayOutputStream()
                    fragments.write(frame.payload)
                }
            }

            WsFrames.OP_CONT -> {
                fragments.write(frame.payload)
                if (frame.fin) {
                    emit(fragmentOpcode, fragments.toByteArray())
                    fragmentOpcode = -1
                }
            }
        }
    }

    private fun emit(opcode: Int, payload: ByteArray) {
        if (opcode == WsFrames.OP_TEXT) listener.onText(String(payload, Charsets.UTF_8))
    }

    /**
     * 控制帧（pong / CLOSE 回显）回复：一律丢到专用写线程，**绝不在 readLoop 线程同步写**。
     *
     * 此前 pong 在 readLoop 线程直接写 socket —— SO_TIMEOUT 只管 read，write 在 TCP 死链
     * （拔网线 / NAT 超时）时会阻塞到内核重传超时（分钟级）：readLoop 卡住、上层还以为
     * 连接活着，重连被白白推迟。入队瞬间捕获 output，cleanup() 随后置空 output
     * 也不影响已在队列里的这帧写入；写入若因 socket 已关而失败，吞掉即可。
     */
    private fun sendControl(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        enqueue {
            try {
                val frame = WsFrames.encode(opcode, payload, randomMaskKey())
                synchronized(writeLock) {
                    out.write(frame)
                    out.flush()
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun enqueue(block: () -> Unit): Boolean = try {
        writeExecutor.execute(block)
        true
    } catch (_: java.util.concurrent.RejectedExecutionException) {
        false
    }

    // A write blocked on a half-open TCP connection cannot close its own socket.
    fun abort() {
        stopped = true
        isOpen = false
        Thread({ cleanup() }, "ws-abort").apply { isDaemon = true }.start()
    }

    private fun cleanup() {
        stopped = true
        writeExecutor.shutdown()
        isOpen = false
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        output = null
    }

    private fun notifyClosed(code: Int, reason: String) {
        synchronized(this) {
            if (closedNotified) return
            closedNotified = true
        }
        listener.onClosed(code, reason)
    }

    private class WsUri(val host: String, val port: Int, val path: String, val authority: String, val secure: Boolean)

    private fun parseUrl(raw: String): WsUri {
        val uri = java.net.URI(raw).parseServerAuthority()
        require(uri.scheme == "wss" || uri.scheme == "ws")
        val secure = uri.scheme == "wss"
        val port = if (uri.port != -1) uri.port else if (secure) 443 else 80
        return WsUri(uri.host.removeSurrounding("[", "]"), port, uri.rawPath.ifBlank { "/" },
            uri.rawAuthority, secure)
    }

    private fun randomMaskKey(): ByteArray = ByteArray(4).also { Random().nextBytes(it) }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 120_000
        private const val MAX_FRAME_BYTES = 4L * 1024 * 1024
    }
}

/**
 * 帧编解码。抽出来是为了能在单元测试里验证（不需要真连服务器）。
 */
object WsFrames {

    const val OP_CONT = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    fun encode(opcode: Int, payload: ByteArray, maskKey: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x80 or (opcode and 0x0F)) // FIN + opcode
        val masked = maskKey != null && maskKey.size == 4
        val len = payload.size
        when {
            len < 126 -> out.write((if (masked) 0x80 else 0) or len)
            len < 65536 -> {
                out.write((if (masked) 0x80 else 0) or 126)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }

            else -> {
                out.write((if (masked) 0x80 else 0) or 127)
                for (i in 7 downTo 0) out.write(((len.toLong() shr (8 * i)) and 0xFF).toInt())
            }
        }
        if (masked) {
            out.write(maskKey!!, 0, 4)
            out.write(mask(payload, maskKey))
        } else {
            out.write(payload, 0, payload.size)
        }
        return out.toByteArray()
    }

    /** 客户端 → 服务端必须掩码；异或同一个 key 即可还原 */
    fun mask(payload: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(payload.size)
        for (i in payload.indices) out[i] = (payload[i].toInt() xor key[i % 4].toInt()).toByte()
        return out
    }

    /** 解析一帧（长度必须刚好覆盖整帧） */
    fun decode(raw: ByteArray): Frame {
        require(raw.size >= 2) { "帧太短" }
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val fin = b0 and 0x80 != 0
        val opcode = b0 and 0x0F
        val masked = b1 and 0x80 != 0
        var len = (b1 and 0x7F).toLong()
        var pos = 2
        if (len == 126L) {
            require(raw.size >= 4)
            len = (((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)).toLong()
            pos = 4
        } else if (len == 127L) {
            require(raw.size >= 10)
            len = 0
            for (i in 0 until 8) len = (len shl 8) or (raw[2 + i].toLong() and 0xFF)
            pos = 10
        }
        val key = if (masked) {
            require(raw.size >= pos + 4)
            raw.copyOfRange(pos, pos + 4).also { pos += 4 }
        } else null
        val payload = raw.copyOfRange(pos, minOf(raw.size, pos + len.toInt()))
        return Frame(fin, opcode, if (key != null) mask(payload, key) else payload)
    }

    /** 服务端握手应答里应出现 Sec-WebSocket-Accept: base64(sha1(key + GUID)) */
    fun acceptKey(clientKey: String): String {
        val sha1 = java.security.MessageDigest.getInstance("SHA-1")
            .digest((clientKey + GUID).toByteArray(Charsets.ISO_8859_1))
        return Base64Codec.encode(sha1)
    }
}

/**
 * 极简 Base64 编码。
 *
 * 不用 java.util.Base64（API 26+）也不用 android.util.Base64（纯 JVM 单测里不可用），
 * 这样握手逻辑在 minSdk 24 和 JVM 单元测试里都能跑。
 */
object Base64Codec {
    private const val TABLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(data: ByteArray): String {
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else -1
            sb.append(TABLE[b0 shr 2])
            sb.append(TABLE[((b0 and 0x03) shl 4) or (if (b1 >= 0) b1 shr 4 else 0)])
            sb.append(if (b1 >= 0) TABLE[((b1 and 0x0F) shl 2) or (if (b2 >= 0) b2 shr 6 else 0)] else '=')
            sb.append(if (b2 >= 0) TABLE[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }
}
