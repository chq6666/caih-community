package com.example.myapplication12.media

import com.example.myapplication12.core.CacheCapacity
import com.example.myapplication12.core.Song
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/** Captured before leaving the UI thread. Never derive identity from a short-lived sid. */
internal data class AudioIdentity(
    val scope: String, val src: String, val compact: Boolean, val mode: String,
) {
    val publicLibrary get() = publicPath.matches(src)
    val id: String by lazy { digest("$scope\n$mode\n$compact\n$src") }

    companion object {
        private val publicPath = Regex("/music[0-9]*/[^/]+")
        private const val HEX = "0123456789abcdef"
        private fun digest(text: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            return buildString(64) {
                bytes.forEach { b -> append(HEX[(b.toInt() ushr 4) and 15]); append(HEX[b.toInt() and 15]) }
            }
        }

        fun scope(server: String, query: String) = digest(server + "\n" + query)
        fun of(server: String, song: Song, mode: String) =
            AudioIdentity(scope(server, song.urlQuery), song.src, song.compactTags,
                if (song.compactTags) mode else "original")
    }
}

/** Single disk executor owns all mutations. The metadata rename commits a complete audio file.
 * Missing, interrupted and truncated files never become playable entries, including after a crash. */
internal class AudioFileStore(
    private val dir: File,
    limit: Long = CacheCapacity.DEFAULT_MB * CacheCapacity.MB,
) {
    var limit: Long = limit
        private set

    init { require(limit > 0) }

    fun resize(newLimit: Long) {
        require(newLimit > 0)
        limit = newLimit
        prune(0)
    }

    data class Entry(val key: AudioIdentity, val name: String, val size: Long, val etag: String?, val partial: Boolean = false)
    data class Snapshot(val entries: Map<AudioIdentity, Entry>, val bytes: Long)
    private val index = LinkedHashMap<AudioIdentity, Entry>()
    private val suffixes = listOf("audio", "info", "tags", "lrc")
    private companion object {
        const val MAX_TAGS = 1024 * 1024
        const val MAX_LYRICS = 512 * 1024
    }
    private fun file(key: AudioIdentity, ext: String) = File(dir, key.id + "." + ext)
    fun temp(): File {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create audio cache")
        return File.createTempFile("stream-", ".part", dir)
    }

    fun initialize() {
        index.clear()
        dir.listFiles()?.filter { it.name.endsWith(".info") }?.forEach { info ->
            val entry = runCatching {
                DataInputStream(info.inputStream().buffered()).use { data ->
                    val version = data.readInt()
                    require(version == 1 || version == 2)
                    val key = AudioIdentity(data.readUTF(), data.readUTF(), data.readBoolean(), data.readUTF())
                    val item = Entry(key, data.readUTF(), data.readLong(), data.readUTF().ifEmpty { null },
                        partial = version >= 2 && data.readBoolean())
                    require(info == file(key, "info") && key.mode in setOf("original","auto","lite"))
                    require(item.size in 1..limit && file(key, "audio").length() == item.size)
                    item
                }
            }.getOrNull()
            if (entry != null) index[entry.key] = entry
        }
        val keep = index.keys.flatMap { key -> suffixes.map { file(key, it).name } }.toHashSet()
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name !in keep ||
                    f.extension == "tags" && f.length() !in 1L..MAX_TAGS ||
                    f.extension == "lrc" && f.length() !in 1L..MAX_LYRICS)) f.delete()
        }
        prune(0)
    }

    fun snapshot(): Snapshot {
        val invalid = index.values.filter {
            file(it.key, "audio").length() != it.size || !file(it.key, "info").isFile
        }
        invalid.forEach { remove(it.key) }
        return Snapshot(index.toMap(), dir.listFiles()?.sumOf { it.length() } ?: 0L)
    }

    fun find(key: AudioIdentity): Entry? = index[key]
    fun validatedAt(key: AudioIdentity): Long = file(key,"info").lastModified()
    fun markValidated(key: AudioIdentity) { file(key, "info").setLastModified(System.currentTimeMillis()) }

    fun open(entry: Entry): FileInputStream? {
        if (index[entry.key] !== entry) return null
        val audio = file(entry.key, "audio")
        val stream = runCatching { audio.inputStream() }.getOrNull()
        if (stream == null || !file(entry.key,"info").isFile || audio.length() != entry.size) {
            stream?.close()
            remove(entry.key)
            return null
        }
        audio.setLastModified(System.currentTimeMillis())
        return stream
    }

    fun remove(key: AudioIdentity) {
        index.remove(key)
        suffixes.forEach { file(key,it).delete() }
    }

    private fun used(e: Entry) = e.size + file(e.key, "info").length() +
        file(e.key, "tags").length() + file(e.key, "lrc").length()

    /** Limit includes cover/lyrics and the index, not just the audio length. */
    private fun prune(incoming: Long, protect: AudioIdentity? = null): Boolean {
        var total = index.values.sumOf(::used) + incoming
        if (total > limit) {
            val oldest = index.values.map { it to file(it.key, "audio").lastModified() }.sortedBy { it.second }
            for ((old, _) in oldest) {
                if (old.key == protect) continue
                total -= used(old)
                remove(old.key)
                if (total <= limit) break
            }
        }
        return total <= limit
    }

    fun reserve(size: Long): Boolean = size in 1..limit && prune(size)

    /** Only retain bytes from the start up to the first gap. A seek can leave holes. */
    fun publishPrefix(temp: File, entry: Entry, available: Long): Boolean {
        val prior = find(entry.key)
        if (available !in 16384L..limit || available > temp.length() ||
            (prior != null && (!prior.partial || prior.size >= available))) return false
        val prefix = this.temp()
        return try {
            temp.inputStream().use { input ->
                prefix.outputStream().use { output ->
                    val block = ByteArray(64 * 1024)
                    var remaining = available
                    while (remaining > 0) {
                        val n = input.read(block, 0, minOf(block.size.toLong(), remaining).toInt())
                        if (n <= 0) return false
                        output.write(block, 0, n)
                        remaining -= n
                    }
                }
            }
            publish(prefix, entry.copy(size = available, partial = true))
        } finally { prefix.delete() }
    }

    fun publish(temp: File, entry: Entry): Boolean {
        val key = entry.key
        if (temp.parentFile != dir || !temp.name.endsWith(".part") || entry.size !in 1..limit ||
            temp.length() != entry.size) return false
        val meta = this.temp()
        try {
            DataOutputStream(meta.outputStream().buffered()).use { out ->
                out.writeInt(2)
                out.writeUTF(key.scope)
                out.writeUTF(key.src)
                out.writeBoolean(key.compact)
                out.writeUTF(key.mode)
                out.writeUTF(entry.name)
                out.writeLong(entry.size)
                out.writeUTF(entry.etag.orEmpty())
                out.writeBoolean(entry.partial)
            }
            val incoming = entry.size + meta.length()
            if (incoming > limit) return false
            remove(key)
            if (!prune(incoming) || !temp.renameTo(file(key,"audio"))) return false
            if (!meta.renameTo(file(key,"info"))) {
                remove(key)
                return false
            }
            index[key] = entry
            return true
        } finally { meta.delete() }
    }

    fun writeTags(key: AudioIdentity, data: ByteArray) {
        writeSidecar(key, "tags", data, MAX_TAGS)
    }

    fun writeLyrics(key: AudioIdentity, text: String) {
        if (text.length > MAX_LYRICS || text.isBlank()) return
        writeSidecar(key, "lrc", text.toByteArray(Charsets.UTF_8), MAX_LYRICS)
    }

    private fun writeSidecar(key: AudioIdentity, ext: String, data: ByteArray, maxBytes: Int) {
        val entry = index[key] ?: return
        if (data.size !in 1..maxBytes) return
        val target = file(key, ext)
        val delta = data.size - target.length()
        if (used(entry) + delta > limit) return
        val tmp = temp()
        try {
            tmp.writeBytes(data)
            // Android replaces an existing file atomically within one directory. Never unlink
            // the old file first. Evict other songs only once the replacement is committed.
            if (!tmp.renameTo(target)) {
                if (File.separatorChar != '\\' || !target.isFile) return
                // JVMs on Windows may refuse to rename over an existing destination.
                val old = File(dir, tmp.name + ".old")
                if (!target.renameTo(old)) return
                if (!tmp.renameTo(target)) {
                    old.renameTo(target)
                    return
                }
                old.delete()
            }
            if (delta > 0) prune(0, key)
        } finally { tmp.delete() }
    }

    // Called by a metadata worker with an immutable key. A concurrent unlink is a cache miss.
    fun readPrefix(key: AudioIdentity, limit: Int): ByteArray? = runCatching {
        val audio = file(key, "audio")
        val size = minOf(audio.length(), limit.toLong()).toInt()
        if (size <= 0) return null
        DataInputStream(audio.inputStream()).use { input -> ByteArray(size).also { input.readFully(it) } }
    }.getOrNull()

    fun readTags(key: AudioIdentity): ByteArray? = readSidecar(key, "tags", MAX_TAGS)

    fun readLyrics(key: AudioIdentity): String? = runCatching {
        readSidecar(key, "lrc", MAX_LYRICS)?.decodeToString(throwOnInvalidSequence = true)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun readSidecar(key: AudioIdentity, ext: String, maxBytes: Int): ByteArray? = runCatching {
        val f = file(key, ext)
        if (f.length() in 1L..maxBytes) f.readBytes() else null
    }.getOrNull()

    fun clear(): Boolean {
        index.clear()
        if (!dir.exists()) return true
        val files = dir.listFiles() ?: return false
        files.forEach { if (it.isFile) it.delete() }
        return dir.listFiles()?.isEmpty() == true
    }
}
