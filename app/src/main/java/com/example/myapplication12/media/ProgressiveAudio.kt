package com.example.myapplication12.media

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.TreeMap
import java.util.concurrent.Executors

/**
 * One download feeds the decoder and the cache. A seek can move the writer ahead of a
 * hole, so neither the file length nor a successful tail read proves that a song is ready.
 * The owner may rename or unlink the file while the decoder still uses our open descriptor.
 */
internal class ProgressiveAudio(
    private val url: String,
    private val temp: File,
    private val maxBytes: Long,
    private val onReady: (Long, String?) -> Unit,
    private val onComplete: () -> Unit,
    private val onFailure: (Exception) -> Unit,
) : Closeable {
    private companion object {
        const val SEEK_AHEAD = 96 * 1024L
        // Android's disconnect() can wait for a socket read. Never invoke it on the UI thread.
        val cleanup = Executors.newFixedThreadPool(2) { task ->
            Thread(task, "cache-close").apply { isDaemon = true }
        }
    }

    private class Transfer(val connection: HttpURLConnection, var cursor: Long, var end: Long) {
        @Volatile var cancelled = false
    }

    private val lock = Object()
    private val spans = TreeMap<Long, Long>() // disjoint [start, end) intervals
    private val demands = mutableListOf<Long>()
    private var file: RandomAccessFile? = null
    private var active: Transfer? = null
    private var failure: Exception? = null
    private var length = -1L
    private var validator: String? = null
    @Volatile private var closed = false
    @Volatile private var finalSize = -1L

    /** Stays unknown until all ranges or the final chunk have been verified and flushed. */
    val completedSize: Long get() = finalSize

    /** A seek may leave holes. Only the uninterrupted prefix is safe to save after close. */
    val contiguousBytes: Long get() = synchronized(lock) { spans[0L] ?: 0L }

    /** Run once on a worker. onReady receives -1 when the server streams chunks. */
    fun run() {
        if (closed) return
        try {
            if (maxBytes <= 0) throw IOException("No room to cache audio")
            if (!temp.isFile || temp.length() != 0L) throw IOException("Cache file unavailable")
            val handle = RandomAccessFile(temp, "rw")
            synchronized(lock) {
                if (closed) {
                    handle.close()
                    return
                }
                file = handle
            }
            val channel = handle.channel
            val block = ByteArray(32 * 1024)
            while (!closed) {
                val task = nextTransfer() ?: break
                try {
                    download(task, channel, block)
                } catch (error: IOException) {
                    if (!task.cancelled) throw error
                } finally {
                    synchronized(lock) { active = null }
                    task.connection.disconnect()
                }
            }
            if (closed) return
            if (spans[0L] != length || channel.size() != length) throw EOFException("Incomplete song")
            channel.force(false)
            synchronized(lock) {
                if (closed) return
                finalSize = length
            }
            onComplete()
        } catch (error: Exception) {
            synchronized(lock) {
                if (closed) return
                failure = error
                lock.notifyAll()
            }
            try {
                onFailure(error)
            } finally {
                close()
            }
        }
    }

    // Prefer a pending decoder read. Once that range finishes, fill the earliest gap.
    private fun nextTransfer(): Transfer? {
        val firstGap = spans[0L] ?: 0L
        if (closed || firstGap == length) return null
        val connection = URL(url).openConnection() as HttpURLConnection
        return synchronized(lock) {
            if (closed) return null
            val start = nextDemand() ?: firstGap
            val end = spans.ceilingKey(start) ?: length
            Transfer(connection, start, end).also { active = it }
        }
    }

    private fun download(task: Transfer, channel: FileChannel, block: ByteArray) {
        val initial = length < 0
        val http = task.connection
        http.connectTimeout = 8_000
        http.readTimeout = 15_000
        http.useCaches = false
        http.instanceFollowRedirects = false
        http.setRequestProperty("Accept-Encoding", "identity")
        if (!initial) {
            val etag = validator ?: throw IOException("Missing range validator")
            http.setRequestProperty("Range", "bytes=${task.cursor}-${task.end - 1}")
            http.setRequestProperty("If-Range", etag)
        }
        if (task.cancelled) return
        val code = http.responseCode
        if (task.cancelled) return
        val size = responseLength(http, initial)
        val etag = http.getHeaderField("ETag")
        val range = http.getHeaderField("Content-Range")
        if (http.contentEncoding?.equals("identity", true) == false) throw IOException("Invalid audio encoding")
        if (http.headerFields.any { (name, values) ->
                name.equals("Cache-Control", true) && values.any { value ->
                    value.split(',').any { it.substringBefore('=').trim().equals("no-store", true) }
                }
            }) throw IOException("Response forbids caching")
        val type = http.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (type != null && !type.startsWith("audio/") &&
            type !in listOf("application/octet-stream", "application/mp4", "video/mp4")
        ) throw IOException("Expected an audio file")
        if (initial) {
            if (code != 200 || range != null) throw IOException("Invalid initial audio response")
            synchronized(lock) {
                if (closed) return
                // Don't split a stream whose end or byte identity is still unknown.
                validator = etag?.takeIf { size > 0 && it.length >= 2 && it.first() == '"' && it.last() == '"' }
                length = size
                task.end = size
                lock.notifyAll()
            }
            onReady(size, etag)
        } else {
            val expected = "bytes ${task.cursor}-${task.end - 1}/$length"
            if (code != 206 || etag != validator || (size >= 0 && size != task.end - task.cursor) ||
                !range.equals(expected, true)
            ) throw IOException("Audio changed or returned an unexpected range")
        }

        if (task.cancelled) return
        http.inputStream.use { input ->
            val limit = if (task.end < 0) maxBytes else task.end
            while (!task.cancelled && task.cursor < limit) {
                val count = input.read(block, 0, minOf(limit - task.cursor, block.size.toLong()).toInt())
                if (count == -1 && task.end < 0) break
                if (count <= 0) throw EOFException("Truncated audio response")
                if (closed) return
                val bytes = ByteBuffer.wrap(block, 0, count)
                while (bytes.hasRemaining()) {
                    if (channel.write(bytes, task.cursor + bytes.position()) <= 0) throw IOException("Cache write stalled")
                }
                synchronized(lock) {
                    if (closed) return
                    val previous = spans.floorEntry(task.cursor)
                    val start = if (previous?.value == task.cursor) previous.key else task.cursor
                    task.cursor += count
                    spans[start] = spans.remove(task.cursor) ?: task.cursor
                    lock.notifyAll()
                    prioritizeReader()
                }
            }
            if (task.cancelled) return
            // HttpURLConnection decodes chunk framing and rejects premature EOF. At the
            // exact limit we still need to consume the terminator, or reject one extra byte.
            if (size < 0 && task.cursor == limit && input.read() != -1) {
                throw IOException("Audio exceeded the expected size")
            }
            if (task.end < 0) {
                if (task.cursor == 0L) throw EOFException("Empty audio stream")
                synchronized(lock) {
                    if (closed) return
                    length = task.cursor
                    task.end = length
                    lock.notifyAll()
                }
            }
        }
    }

    private fun responseLength(http: HttpURLConnection, initial: Boolean): Long {
        val headers = http.headerFields
        fun field(name: String): String? {
            val values = headers.entries.filter { it.key.equals(name, true) }.flatMap { it.value }
            if (values.size > 1) throw IOException("Ambiguous audio response framing")
            return values.singleOrNull()
        }
        val encoding = field("Transfer-Encoding")
        val declared = field("Content-Length")
        if (declared == null) {
            // A plain connection close cannot prove a full song arrived. A seek response
            // has an independent, exact byte count from its validated Content-Range.
            if (encoding.equals("chunked", true) || (!initial && encoding == null)) return -1L
            throw IOException("Missing audio length or unsupported transfer encoding")
        }
        val size = declared.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
            ?: throw IOException("Invalid audio length")
        if (encoding != null || size !in 1L..maxBytes) throw IOException("Invalid audio length or encoding")
        return size
    }

    // Only called with lock held. Avoid replacing a connection for a small forward skip.
    private fun prioritizeReader() {
        val task = active ?: return
        if (task.cancelled || task.cursor == task.end || validator == null) return
        val target = nextDemand() ?: return
        if (target in task.cursor until task.end && target - task.cursor <= SEEK_AHEAD) return
        task.cancelled = true
        cleanup.execute { runCatching { task.connection.disconnect() } }
    }

    private fun nextDemand() = demands.firstOrNull { it < length && available(it) == 0L }

    private fun available(position: Long): Long =
        ((spans.floorEntry(position)?.value ?: 0L) - position).coerceAtLeast(0L)

    @Throws(IOException::class)
    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        require(position >= 0 && offset >= 0 && size >= 0 && offset <= buffer.size - size)
        if (size == 0) return 0
        val source: FileChannel
        val count: Int
        synchronized(lock) {
            try {
                while (true) {
                    failure?.let { throw IOException("Failed reading song", it) }
                    if (closed) throw IOException("Audio closed")
                    if (length >= 0 && position >= length) return -1
                    val ready = available(position)
                    if (ready > 0) {
                        source = file!!.channel
                        count = minOf(ready, size.toLong()).toInt()
                        break
                    }
                    if (position !in demands) demands.add(position)
                    prioritizeReader()
                    lock.wait()
                }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            } finally {
                demands.remove(position)
            }
        }
        return source.read(ByteBuffer.wrap(buffer, offset, count), position)
    }

    override fun close() {
        val task: Transfer?
        val handle: RandomAccessFile?
        synchronized(lock) {
            if (closed) return
            closed = true
            task = active
            task?.cancelled = true
            handle = file
            file = null
            lock.notifyAll()
        }
        cleanup.execute {
            runCatching { handle?.close() }
            runCatching { task?.connection?.disconnect() }
        }
    }
}
