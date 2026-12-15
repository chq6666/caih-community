package com.example.myapplication12.media

import com.example.myapplication12.core.AudioTags
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.Song
import com.example.myapplication12.net.Http
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/** Inject every request, including failures. No network or Android runtime is needed. */
class SongMetadataTest {
    private val playlist = "yhDemo_private"
    private val track = Song(
        index = 0, name = "显示曲名", src = "/$playlist/Mist%20%2B%20Rain.mp3",
        urlQuery = "?u=owner%2Btest%20name", compactTags = true,
    )
    private val timed = "[00:02:50]风吹过海\n[00:04]岸边"

    private fun id3(title: String = "一首歌"): ByteArray {
        val audio = byteArrayOf(-1, -5, 1, 2)
        val bytes = MediaTagger.embed(audio, "mp3", title, "", "", null, timed)
        return bytes.copyOf(bytes.size - audio.size)
    }

    private fun load(
        song: Song = track,
        memory: AudioTags? = null,
        saved: String? = null,
        tags: ByteArray? = null,
        prefix: ByteArray? = null,
        force: Boolean = false,
        current: () -> Boolean = { true },
        request: (String, Int?, Int) -> Http.Response? = { url, _, _ -> error("Unexpected request to $url") },
    ): SongMetadata.Result = SongMetadata.load(
        song, playlist, memory, force, current, cached = { tags to saved }, prefix = { prefix }, request = request,
    )

    @Test fun existingLyricsDoNotRequestAnyNetworkResource() {
        val bytes = id3()
        for ((source, result) in listOf(
            "memory" to load(memory = AudioTags(null, timed)),
            "saved" to load(saved = timed),
            "cached-tags" to load(tags = bytes),
            "cached-original" to load(prefix = bytes),
        )) {
            assertEquals(source, result.source)
            assertEquals(listOf("风吹过海", "岸边"), result.lines.map { it.en })
            assertFalse(result.requestFailed)
            assertNull(result.bytesToSave)
        }
        val plain = load(saved = "无时间轴的歌词")
        assertEquals("无时间轴的歌词", plain.plain)
        assertTrue(plain.lines.isEmpty())
    }

    @Test fun emptyCacheAndUnavailableCompactTagsFallBackToOriginal() {
        val calls = mutableListOf<String>()
        val bytes = id3()
        val result = load(tags = ByteArray(0), saved = " ", prefix = ByteArray(0)) { url, _, _ ->
            calls += url
            when (url) {
                track.tagUrl -> null
                track.url -> Http.Response(206, bytes)
                else -> error("Original already contains lyrics")
            }
        }
        assertEquals(listOf(track.tagUrl, track.url), calls)
        assertEquals("original", result.source)
        assertEquals(timed, result.tags.lyrics)
        assertArrayEquals(bytes, result.bytesToSave)
    }

    @Test fun onlyRequestTheDeclaredId3SizeWhenTheFirstProbeIsTooShort() {
        val bytes = id3("长标题".repeat(3200))
        val lengths = mutableListOf<Int>()
        val result = load(song = track.copy(compactTags = false)) { url, limit, _ ->
            assertEquals(track.url, url)
            val requested = requireNotNull(limit)
            lengths += requested
            Http.Response(206, bytes.copyOf(minOf(requested, bytes.size)))
        }
        assertEquals(listOf(16 * 1024, bytes.size), lengths)
        assertEquals(timed, result.tags.lyrics)
        assertArrayEquals(bytes, result.bytesToSave)
    }

    @Test fun privatePlaylistPreservesTheEncodedQueryAndUsesTheFilenameForSidecar() {
        val calls = mutableListOf<String>()
        val result = load(memory = AudioTags(null, null)) { url, _, _ ->
            calls += url
            when (calls.size) {
                1 -> Http.Response(404, ByteArray(0))
                2 -> Http.Response(206, byteArrayOf(-1, -5, 1, 2))
                3 -> Http.Response(200, timed.toByteArray())
                else -> error("Unexpected retry")
            }
        }
        val base = Config.BASE_URL
        val query = "?u=owner%2Btest%20name"
        assertEquals(listOf(
            "$base/tags/$playlist/Mist%20%2B%20Rain.mp3$query",
            "$base/$playlist/Mist%20%2B%20Rain.mp3$query",
            "$base/lyrics/$playlist/Mist%20%2B%20Rain$query",
        ), calls)
        assertEquals("sidecar", result.source)
        assertEquals(2, result.lines.size)
        assertNull(result.bytesToSave)
        assertFalse(result.requestFailed)
    }

    @Test fun staleLoadsNeverStartTheNextRequest() {
        assertTrue(load(current = { false }).lines.isEmpty())
        var current = true
        val calls = mutableListOf<String>()
        val result = load(current = { current }) { url, _, _ ->
            calls += url
            current = false
            Http.Response(404, ByteArray(0))
        }
        assertEquals(listOf(track.tagUrl), calls)
        assertTrue(result.lines.isEmpty())
        assertNull(result.bytesToSave)
    }

    @Test fun accessDeniedStopsTheWholeFallbackChainAndIgnoresTheBody() {
        for (denyAt in 1..2) {
            val calls = mutableListOf<String>()
            val result = load { url, _, _ ->
                calls += url
                if (calls.size == denyAt) Http.Response(403, id3())
                else Http.Response(404, ByteArray(0))
            }
            assertEquals(listOf(track.tagUrl, track.url).take(denyAt), calls)
            assertTrue(result.requestFailed)
            assertTrue(result.lines.isEmpty())
            assertNull(result.tags.lyrics)
            assertNull(result.bytesToSave)
        }
    }

    @Test fun failedForcedRefreshKeepsThePreviousLyricsAndArtwork() {
        val cover = byteArrayOf(1, 2, 3)
        for (existing in listOf(timed, null)) {
            val calls = mutableListOf<String>()
            val result = load(
                memory = AudioTags(cover, existing), saved = if (existing == null) timed else null, force = true,
            ) { url, _, _ ->
                calls += url
                Http.Response(503, ByteArray(0))
            }
            assertTrue(calls.isNotEmpty())
            assertTrue(result.requestFailed)
            assertEquals(if (existing == null) "saved" else "memory", result.source)
            assertEquals(timed, result.tags.lyrics)
            assertArrayEquals(cover, result.tags.cover)
            assertEquals(2, result.lines.size)
            assertNull(result.bytesToSave)
        }
    }

    @Test fun sidecarsDecodeUtfByteOrderMarksAndGb18030() {
        for (body in listOf(
            byteArrayOf(-17, -69, -65) + timed.toByteArray(Charsets.UTF_8),
            byteArrayOf(-1, -2) + timed.toByteArray(Charsets.UTF_16LE),
            byteArrayOf(-2, -1) + timed.toByteArray(Charsets.UTF_16BE),
            timed.toByteArray(Charset.forName("GB18030")),
        )) {
            val result = load(song = track.copy(compactTags = false)) { url, _, _ ->
                if (url == track.url) Http.Response(206, ByteArray(0)) else Http.Response(200, body)
            }
            assertEquals("sidecar", result.source)
            assertEquals(timed, result.tags.lyrics)
            assertEquals(2.5, result.lines.first().timeSec, 0.001)
            assertEquals("风吹过海", result.lines.first().en)
        }
    }
}
