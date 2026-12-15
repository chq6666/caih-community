package com.example.myapplication12.media

import com.example.myapplication12.core.AudioTags
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.LyricsLine
import com.example.myapplication12.core.Song
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import java.nio.charset.Charset

/** A cached rendition and its source metadata have different availability. Never infer that one
 * endpoint is offline from the playlist status or from a local audio hit. */
internal object SongMetadata {
    data class Result(
        val tags: AudioTags,
        val lines: List<LyricsLine>,
        val plain: String?,
        val bytesToSave: ByteArray?,
        val source: String,
        val requestFailed: Boolean,
    )

    fun load(
        song: Song, playlistId: String?, memory: AudioTags?, force: Boolean,
        current: () -> Boolean, cached: () -> Pair<ByteArray?, String?>, prefix: () -> ByteArray?,
        request: (String, Int?, Int) -> Http.Response? = Http::request,
    ): Result {
        var cover: ByteArray? = memory?.cover
        var raw: String? = null
        var lines = emptyList<LyricsLine>()
        var plain: String? = null
        var origin = "none"
        var save: ByteArray? = null
        var failed = false
        var denied = false
        fun accept(text: String?, source: String): Boolean {
            if (text.isNullOrBlank() || lines.isNotEmpty()) return false
            val parsed = LrcParser.parse(text)
            val simple = if (parsed.isEmpty()) LrcParser.plainText(text) else null
            if (parsed.isEmpty() && (simple == null || plain != null)) return false
            lines = parsed
            plain = simple
            raw = text
            origin = source
            return true
        }
        fun inspect(bytes: ByteArray?, source: String, network: Boolean = false) {
            if (bytes == null || bytes.isEmpty()) return
            val tags = TagReader.read(bytes)
            val better = accept(tags.lyrics, source)
            val gotCover = tags.cover != null && (cover == null || force)
            if (gotCover) cover = tags.cover
            if (network && (gotCover || (better && cover == null)) && bytes.size <= Config.METADATA_RANGE_BYTES)
                save = bytes
        }
        fun get(url: String, limit: Int?, timeout: Int): ByteArray? {
            if (!current() || denied) return null
            val response = request(url, limit, timeout)
            if (response == null || response.code >= 500 || response.code == 429) failed = true
            if (response?.code == 401 || response?.code == 403) denied = true
            return response?.takeIf { it.isOk }?.body
        }
        fun result() = Result(AudioTags(cover, raw), lines, plain, save, origin, failed || denied)

        val (cachedTags, cachedText) = cached()
        if (!force) {
            accept(memory?.lyrics, "memory")
            accept(cachedText, "saved")
            inspect(cachedTags, "cached-tags")
            if (lines.isEmpty() && plain == null) inspect(prefix(), "cached-original")
            if (raw != null) return result()
        }

        // Compact replies contain metadata only. For AAC playback this URL still points at the original.
        if (song.compactTags) inspect(get(song.tagUrl, Config.METADATA_RANGE_BYTES, 4500), "tags", true)
        if (lines.isEmpty() && !denied && current()) {
            // Most MP3 tags fit the probe. Read more only when the ID3 header declares a larger block.
            val mp3 = song.extension == "mp3"
            val limit = if (mp3) 16 * 1024 else Config.METADATA_RANGE_BYTES
            var original = get(song.url, limit, 4500)
            if (mp3 && original != null && original.size >= 10 && original[0] == 73.toByte() &&
                original[1] == 68.toByte() && original[2] == 51.toByte()) {
                var size = 0
                for (i in 6..9) size = (size shl 7) or (original[i].toInt() and 127)
                size = (size + 10).coerceAtMost(Config.METADATA_RANGE_BYTES)
                if (size > original.size && original.size == limit) {
                    original = get(song.url, size, 5500) ?: original
                } else if (size < original.size) original = original.copyOf(size)
            }
            inspect(original, "original", true)
        }
        if (lines.isEmpty() && !playlistId.isNullOrBlank() && !denied && current()) {
            val url = PlaylistApi.lyricsUrl(playlistId, song.baseName, song.urlQuery)
            val sidecar = get(url, 512 * 1024, 4000)
            if (sidecar != null) accept(decodeLyrics(sidecar), "sidecar")
        }
        if (force && raw == null) {
            accept(memory?.lyrics, "memory")
            accept(cachedText, "saved")
            inspect(cachedTags, "cached-tags")
            if (lines.isEmpty()) inspect(prefix(), "cached-original")
        }
        return result()
    }

    internal fun decodeLyrics(bytes: ByteArray): String? {
        if (bytes.isEmpty() || bytes.size > 512 * 1024) return null
        val text = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() ->
                String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> {
                val utf = String(bytes, Charsets.UTF_8)
                if ('\uFFFD' in utf) runCatching { String(bytes, Charset.forName("GB18030")) }.getOrDefault(utf)
                else utf
            }
        }.trimStart('\uFEFF').trim()
        if (text.isBlank() || text.startsWith('<') && !text.matches(Regex("(?s)<[0-9]+:.*")) ||
            text.startsWith('{') || '\u0000' in text) return null
        return text
    }
}
