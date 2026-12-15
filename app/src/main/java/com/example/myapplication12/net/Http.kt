package com.example.myapplication12.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 极简 HTTP 客户端（只用 java.net，不引第三方库）。
 *
 * 网页里用的是 `fetch()`；这里保留同样的“失败即 null”的宽松语义，
 * 因为一起听/歌单加载失败都不应该让界面崩掉。
 */
object Http {

    private const val MAX_RESPONSE = 8 * 1024 * 1024
    private const val USER_AGENT = "CaihMusicPlayer/2.0 (Android)"

    class Response(val code: Int, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
        val isOk: Boolean get() = code in 200..299
    }

    /** Ask the selected server to prepare a cached stream. Never pull the next track's body. */
    internal fun warmStream(url: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 4000
                readTimeout = 12000
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("X-Caih-Hint", "1")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally { conn?.disconnect() }
    }

    /**
     * @param rangeBytes 只取前 N 个字节（对应网页里 `Range: bytes=0-1048575` 的元数据读取）
     */
    fun request(url: String, rangeBytes: Int? = null, timeoutMs: Int = 15000): Response? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", USER_AGENT)
                // Text APIs can be compressed, but Range offsets must refer to the original bytes.
                setRequestProperty("Accept-Encoding", if (rangeBytes == null) "gzip" else "identity")
                if (rangeBytes != null) setRequestProperty("Range", "bytes=0-${rangeBytes - 1}")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = decodedBody(stream, conn.contentEncoding, rangeBytes ?: MAX_RESPONSE)
            Response(code, body)
        } catch (t: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /** 2xx 才返回正文，其它情况（4xx/5xx/超时/断网）返回 null，对应 `fetch` 的 rejected/sad path */
    fun getText(url: String, timeoutMs: Int = 15000): String? {
        val r = request(url, timeoutMs = timeoutMs) ?: return null
        return if (r.isOk) r.text else null
    }

    /** 取前 maxBytes 字节；服务端不支持 Range 时也不会把整首歌读进内存 */
    fun getBytes(url: String, maxBytes: Int, timeoutMs: Int = 30000): ByteArray? {
        val r = request(url, rangeBytes = maxBytes, timeoutMs = timeoutMs) ?: return null
        if (!r.isOk) return null
        return if (r.body.size > maxBytes) r.body.copyOf(maxBytes) else r.body
    }

    internal fun decodedBody(stream: InputStream?, encoding: String?, limit: Int): ByteArray =
        stream?.use { raw ->
            if (encoding.equals("gzip", true)) GZIPInputStream(raw).use { readAtMost(it, limit) }
            else readAtMost(raw, limit)
        } ?: ByteArray(0)

    private fun readAtMost(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(limit, 64 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < limit) {
            val want = minOf(buf.size, limit - total)
            val n = stream.read(buf, 0, want)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    fun postBytes(url: String, body: ByteArray, timeoutMs: Int = 60000): Response? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Accept-Encoding", "gzip")
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                useCaches = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Content-Type", "application/octet-stream")
                setFixedLengthStreamingMode(body.size)
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respBody = decodedBody(stream, conn.contentEncoding, 64 * 1024)
            Response(code, respBody)
        } catch (t: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    fun postText(url: String, body: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15000): Response? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Accept-Encoding", "gzip")
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                useCaches = false
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (headers.keys.none { it.equals("Content-Type", true) }) {
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respBody = decodedBody(stream, conn.contentEncoding, 4 * 1024 * 1024)
            Response(code, respBody)
        } catch (t: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

}
