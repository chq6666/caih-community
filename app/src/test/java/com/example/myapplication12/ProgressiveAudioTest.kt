package com.example.myapplication12

import com.example.myapplication12.media.ProgressiveAudio
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Local raw HTTP fixture so a truncated response can really end before Content-Length. */
class ProgressiveAudioTest {
    @get:Rule val temp = TemporaryFolder()
    private val pool = Executors.newCachedThreadPool()
    private val payload = ByteArray(384 * 1024) { (it * 31 + it / 4096).toByte() }
    private val tag = "\"first\""
    private val requests = CopyOnWriteArrayList<Map<String, String>>()
    private val servers = mutableListOf<ServerSocket>()
    private val sources = mutableListOf<ProgressiveAudio>()

    @After fun cleanup() {
        sources.forEach { it.close() }
        servers.forEach { it.close() }
        pool.shutdownNow()
        pool.awaitTermination(3, TimeUnit.SECONDS)
    }

    private fun server(block: (Map<String, String>, OutputStream) -> Unit): String {
        val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        servers += socket
        pool.execute {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: SocketException) { break }
                pool.submit {
                    client.use {
                        it.soTimeout = 4000
                        val input = it.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val headers = mutableMapOf("request" to (input.readLine() ?: return@use))
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        requests.add(headers)
                        block(headers, it.getOutputStream())
                    }
                }
            }
        }
        return "http://127.0.0.1:${socket.localPort}/song?sid=stable-session"
    }

    private fun OutputStream.headers(
        size: Int? = payload.size,
        status: String = "200 OK",
        etag: String = tag,
        extra: String = "",
    ) {
        val length = if (size == null) "" else "Content-Length: $size\r\n"
        write(("HTTP/1.1 $status\r\nContent-Type: audio/mpeg\r\n" + length +
            "ETag: $etag\r\nConnection: close\r\n$extra\r\n").toByteArray(Charsets.US_ASCII))
        flush()
    }

    private fun OutputStream.chunk(start: Int, count: Int) {
        write((count.toString(16) + "\r\n").toByteArray())
        write(payload, start, count)
        write("\r\n".toByteArray())
        flush()
    }

    private inner class Job(url: String, limit: Long = payload.size.toLong()) {
        val file = temp.newFile()
        val ready = CountDownLatch(1)
        val length = AtomicReference<Long>()
        val validator = AtomicReference<String>()
        val published = AtomicInteger()
        val finalSize = AtomicReference<Long>()
        val error = AtomicReference<Exception>()
        val audio = ProgressiveAudio(url, file, limit, { size, key ->
            length.set(size)
            validator.set(key)
            ready.countDown()
        }, ::complete, { error.set(it) }).also { sources += it }
        val writer = pool.submit { audio.run() }

        private fun complete() {
            finalSize.set(audio.completedSize)
            published.incrementAndGet()
        }

        fun read(position: Long, length: Int) = pool.submit(Callable {
            val bytes = ByteArray(length + 3)
            var read = 0
            while (read < length) {
                val n = audio.readAt(position + read, bytes, 2 + read, length - read)
                if (n <= 0) throw IOException("Unexpected EOF")
                read += n
            }
            assertEquals(0, bytes.first().toInt())
            assertEquals(0, bytes.last().toInt())
            bytes.copyOfRange(2, read + 2)
        })

        fun expectComplete() {
            writer.get(6, TimeUnit.SECONDS)
            assertNull(error.get())
            assertEquals(1, published.get())
            assertEquals(payload.size.toLong(), finalSize.get()!!)
            assertEquals(payload.size.toLong(), audio.contiguousBytes)
            assertArrayEquals(payload, file.readBytes())
        }
    }

    @Test fun chunksFeedTheDecoderBeforeTheTerminatorConfirmsTheFinalSize() {
        for (limit in listOf(payload.size.toLong(), payload.size + 1024L)) {
            val rest = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val job = Job(server { _, out ->
                out.headers(size = null, extra = "Transfer-Encoding: chunked\r\n")
                out.chunk(0, 4096)
                rest.await(6, TimeUnit.SECONDS)
                out.chunk(4096, payload.size - 4096)
                finish.await(6, TimeUnit.SECONDS)
                out.chunk(0, 0)
            }, limit)
            assertArrayEquals(payload.copyOfRange(0, 1024), job.read(0, 1024).get(3, TimeUnit.SECONDS))
            assertEquals(-1L, job.length.get()!!)
            assertEquals(tag, job.validator.get())
            val tail = job.read(payload.size - 100L, 100)
            rest.countDown()
            assertArrayEquals(payload.copyOfRange(payload.size - 100, payload.size), tail.get(3, TimeUnit.SECONDS))
            assertEquals(-1L, job.audio.completedSize)
            assertEquals(0, job.published.get())
            finish.countDown()
            job.expectComplete()
            assertEquals(-1, job.audio.readAt(payload.size.toLong(), ByteArray(1), 0, 1))
        }
        assertEquals(2, requests.size)
        assertTrue(requests.all { it["range"] == null })
    }

    @Test fun incompleteExcessiveEmptyAndAmbiguousChunksNeverPublish() {
        for (case in 0..4) {
            val job = Job(server { _, out ->
                out.headers(size = if (case == 4) 4096 else null, extra = "Transfer-Encoding: chunked\r\n")
                when (case) {
                    0 -> out.chunk(0, 4096) // Connection closes without the final zero chunk.
                    1 -> {
                        out.write("1000\r\n".toByteArray())
                        out.write(payload, 0, 512)
                    }
                    2 -> { out.chunk(0, 4097); out.chunk(0, 0) }
                    3 -> out.chunk(0, 0)
                    4 -> { out.chunk(0, 4096); out.chunk(0, 0) }
                }
            }, 4096L)
            job.writer.get(3, TimeUnit.SECONDS)
            assertNotNull("case $case", job.error.get())
            assertEquals(0, job.published.get())
            assertEquals(-1L, job.audio.completedSize)
            assertTrue(job.file.length() <= 4096L)
        }
    }

    @Test fun firstBytesAreReadableBeforeTheOnlyDownloadFinishes() {
        val rest = CountDownLatch(1)
        val job = Job(server { _, out ->
            out.headers()
            out.write(payload, 0, 4096)
            out.flush()
            rest.await(6, TimeUnit.SECONDS)
            out.write(payload, 4096, payload.size - 4096)
        })
        assertArrayEquals(payload.copyOfRange(133, 333), job.read(133, 200).get(3, TimeUnit.SECONDS))
        assertEquals(payload.size.toLong(), job.length.get()!!)
        assertEquals(tag, job.validator.get())
        assertEquals(0, job.published.get())
        assertEquals(-1, job.audio.readAt(payload.size.toLong(), ByteArray(1), 0, 1))
        rest.countDown()
        job.expectComplete()
        assertEquals(1, requests.size)
        assertEquals("identity", requests.single()["accept-encoding"])
        assertArrayEquals(payload, job.read(0L, payload.size).get(3, TimeUnit.SECONDS))
    }

    // Leave a hole between the first few packets and a read near the end of the song.
    private fun seekServer(reply: (Int, Int, OutputStream) -> Unit) = server { headers, out ->
        val range = headers["range"]
        if (range == null) {
            out.headers()
            for (start in payload.indices step 1024) {
                out.write(payload, start, 1024)
                out.flush()
                Thread.sleep(20)
            }
        } else {
            val start = range.substringAfter('=').substringBefore('-').toInt()
            val end = range.substringAfter('-').toInt()
            reply(start, end, out)
        }
    }

    @Test fun seekReadsTailFirstThenFillsEveryHoleUsingTheSameRepresentation() {
        val fill = CountDownLatch(1)
        val tail = payload.size - 8192
        val job = Job(seekServer { start, end, out ->
            if (start != tail) fill.await(6, TimeUnit.SECONDS)
            out.headers(end - start + 1, "206 Partial Content", tag, "Content-Range: bytes $start-$end/${payload.size}\r\n")
            out.write(payload, start, end - start + 1)
        })
        job.read(0, 1024).get(3, TimeUnit.SECONDS)
        assertArrayEquals(payload.copyOfRange(tail, payload.size), job.read(tail.toLong(), 8192).get(3, TimeUnit.SECONDS))
        assertEquals(payload.size.toLong(), job.file.length())
        assertEquals(0, job.published.get())
        assertTrue(job.audio.contiguousBytes in 1024L until tail.toLong())
        assertEquals(-1L, job.audio.completedSize)
        fill.countDown()
        job.expectComplete()
        assertEquals(3, requests.size)
        assertTrue(requests.all { it["request"] == "GET /song?sid=stable-session HTTP/1.1" })
        assertTrue(requests.drop(1).all { it["if-range"] == tag && it["accept-encoding"] == "identity" })
        assertEquals("bytes=$tail-${payload.lastIndex}", requests[1]["range"])
        assertTrue(requests[2]["range"]!!.endsWith("-${tail - 1}"))
    }

    @Test fun changedValidatorIgnoredRangeAndWrongOffsetNeverPublish() {
        for (case in 0..2) {
            val job = Job(seekServer { start, end, out ->
                val first = if (case == 2) start - 1 else start
                if (case == 1) out.headers() else out.headers(end - start + 1, "206 Partial Content",
                    if (case == 0) "\"changed\"" else tag, "Content-Range: bytes $first-$end/${payload.size}\r\n")
                out.write(payload, start, end - start + 1)
            })
            job.read(0, 100).get(3, TimeUnit.SECONDS)
            job.read(payload.size - 1234L, 300)
            job.writer.get(3, TimeUnit.SECONDS)
            assertTrue(job.error.get() is IOException)
            assertEquals(0, job.published.get())
        }
    }

    @Test fun aChunkedRangeMustAlsoMatchTheAdvertisedByteCountExactly() {
        for (delta in -1..1) {
            val tail = payload.size - 8192
            val job = Job(seekServer { start, end, out ->
                out.headers(null, "206 Partial Content", tag, "Transfer-Encoding: chunked\r\n" +
                    "Content-Range: bytes $start-$end/${payload.size}\r\n")
                out.chunk(start, end - start + 1 + minOf(delta, 0))
                if (delta > 0) out.chunk(0, 1)
                out.chunk(0, 0)
            })
            job.read(0, 1024).get(3, TimeUnit.SECONDS)
            job.read(tail.toLong(), 100)
            if (delta == 0) {
                job.expectComplete()
            } else {
                job.writer.get(3, TimeUnit.SECONDS)
                assertNotNull(job.error.get())
                assertEquals(0, job.published.get())
                assertEquals(-1L, job.audio.completedSize)
            }
        }
    }

    @Test fun closeKeepsOnlyTheContiguousPrefixCountEvenAfterASeek() {
        val release = CountDownLatch(1)
        val tail = payload.size - 8192
        val job = Job(seekServer { start, end, out ->
            if (start != tail) release.await(6, TimeUnit.SECONDS)
            out.headers(end - start + 1, "206 Partial Content", tag, "Content-Range: bytes $start-$end/${payload.size}\r\n")
            out.write(payload, start, end - start + 1)
        })
        job.read(0, 1024).get(3, TimeUnit.SECONDS)
        job.read(tail.toLong(), 8192).get(3, TimeUnit.SECONDS)
        job.audio.close()
        val prefix = job.audio.contiguousBytes
        assertTrue(prefix in 1024L until tail.toLong())
        release.countDown()
        job.writer.get(3, TimeUnit.SECONDS)
        assertEquals(prefix, job.audio.contiguousBytes)
        assertEquals(-1L, job.audio.completedSize)
        assertEquals(0, job.published.get())
        assertNull(job.error.get())
    }

    @Test fun shortOverLimitAndForbiddenResponsesDoNotPublish() {
        for (case in 0..5) {
            val job = Job(server { _, out ->
                when (case) {
                    1 -> out.headers(size = payload.size + 1)
                    2 -> out.headers(extra = "Cache-Control: private, NO-STORE\r\n")
                    3 -> out.headers(extra = "Content-Encoding: gzip\r\n")
                    4 -> out.headers(status = "404 Not Found")
                    5 -> out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
                    else -> out.headers()
                }
                out.write(payload, 0, 1024)
            })
            job.writer.get(3, TimeUnit.SECONDS)
            assertNotNull(job.error.get())
            assertEquals(0, job.published.get())
            if (case == 0) assertEquals(0L, job.ready.count) else assertEquals(1L, job.ready.count)
        }
    }

    @Test fun weakValidatorDoesNotMixBytesFromSeparateResponses() {
        val job = Job(server { _, out ->
            out.headers(etag = "W/$tag")
            out.write(payload, 0, 32)
            out.flush()
            Thread.sleep(100)
            out.write(payload, 32, payload.size - 32)
        })
        assertArrayEquals(payload.copyOfRange(payload.size - 100, payload.size),
            job.read(payload.size - 100L, 100).get(3, TimeUnit.SECONDS))
        job.expectComplete()
        assertEquals(1, requests.size)
    }

    @Test fun closeInterruptsReadersWithoutCallingFailureOrWaitingForNetwork() {
        val releaseServer = CountDownLatch(1)
        val job = Job(server { _, out ->
            out.headers()
            releaseServer.await(6, TimeUnit.SECONDS)
            out.write(payload)
        })
        assertTrue(job.ready.await(3, TimeUnit.SECONDS))
        val waiting = pool.submit(Callable {
            try { job.audio.readAt(0, ByteArray(128), 0, 128); false } catch (_: IOException) { true }
        })
        val closing = pool.submit { job.audio.close() }
        closing.get(1, TimeUnit.SECONDS)
        assertTrue(waiting.get(1, TimeUnit.SECONDS))
        job.audio.close()
        releaseServer.countDown()
        job.writer.get(3, TimeUnit.SECONDS)
        assertNull(job.error.get())
        assertEquals(0, job.published.get())
    }
}
