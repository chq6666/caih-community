package com.example.myapplication12.media

import com.example.myapplication12.core.Playlist
import com.example.myapplication12.core.Song
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** App-private directory. The caller serializes disk access and only saves successful responses. */
internal class PlaylistSnapshotStore(private val root: File) {
    // The token persists across metadata refreshes, but a deleted and re-created playlist
    // gets a fresh one. Even an interrupted cleanup cannot resurrect a deleted track list.
    private data class Row(val playlist: Playlist, val token: UUID) {
        fun file(dir: File) = File(dir, "$token.songs")
    }

    private fun directory(server: String, user: String): File {
        val dir = File(root, "library-" + AudioIdentity.scope(server, user))
        if (dir.canonicalFile != File(root.canonicalFile, dir.name)) throw IOException("Unsafe snapshot directory")
        return dir
    }

    fun saveIndex(server: String, user: String, playlists: List<Playlist>) {
        val dir = directory(server, user)
        val previous = index(dir, user).associateBy { it.playlist.id }
        val counts = playlists.groupingBy { it.id }.eachCount()
        val rows = playlists.mapNotNull { source ->
            if (counts[source.id] != 1) return@mapNotNull null
            val p = visible(source, user) ?: return@mapNotNull null
            val old = previous[p.id]?.takeIf { it.playlist.sameAccess(p) }
            Row(p, old?.token ?: UUID.randomUUID())
        }
        require(rows.size <= MAX_PLAYLISTS)
        write(File(dir, INDEX)) {
            writeInt(rows.size)
            for ((p, token) in rows) {
                writeUTF(p.id)
                writeUTF(p.name)
                writeUTF(p.kind)
                writeBoolean(p.owner != null)
                p.owner?.let { writeUTF(it) }
                writeBoolean(p.isPublic)
                writeInt(p.songCount)
                writeLong(token.mostSignificantBits)
                writeLong(token.leastSignificantBits)
            }
        }
        val live = rows.mapTo(hashSetOf()) { it.file(dir).name }
        dir.listFiles()?.forEach { file ->
            if (file.name != INDEX && file.name !in live && file.isFile) file.delete()
        }
        // Legacy discovery returns populated playlists. A metadata-only response (including a
        // missing/zero songCount) must never overwrite a previously successful track list.
        for (row in rows) if (row.playlist.songs.isNotEmpty()) writeSongs(dir, row, row.playlist.songs)
    }

    fun saveSongs(server: String, user: String, playlist: Playlist, songs: List<Song>) {
        val p = visible(playlist, user) ?: return
        val dir = directory(server, user)
        val row = index(dir, user).firstOrNull { it.playlist.sameAccess(p) } ?: return
        writeSongs(dir, row, songs)
    }

    fun read(server: String, user: String): List<Playlist> {
        val dir = try { directory(server, user) } catch (_: IOException) { return emptyList() }
        return index(dir, user).map { row ->
            val p = row.playlist
            val songs = read(row.file(dir)) {
                require(readUTF() == p.id)
                List(readInt().also { require(it in 0..MAX_SONGS) }) {
                    Song(readInt(), readUTF(), readUTF(), p.urlQuery, readBoolean()).also {
                        require(it.belongsTo(p))
                    }
                }
            } ?: return@map p
            p.copy(songs = songs, songCount = if (songs.isEmpty()) 0 else p.songCount)
        }
    }

    fun clear() {
        if (!root.exists()) return
        val dirs = root.listFiles() ?: throw IOException("Cannot list playlist snapshots")
        var ok = true
        for (dir in dirs) {
            if (!SCOPE.matches(dir.name) || !dir.isDirectory) continue
            if (dir.canonicalFile != File(root.canonicalFile, dir.name)) {
                ok = false
                continue
            }
            dir.listFiles()?.forEach { if (!it.delete()) ok = false }
            if (!dir.delete()) ok = false
        }
        if (!ok) throw IOException("Cannot clear playlist snapshots")
    }

    private fun index(dir: File, user: String): List<Row> = read(File(dir, INDEX)) {
        List(readInt().also { require(it in 0..MAX_PLAYLISTS) }) {
            val p = Playlist(
                id = readUTF(), songs = emptyList(), name = readUTF(), kind = readUTF(),
                owner = if (readBoolean()) readUTF() else null, isPublic = readBoolean(), songCount = readInt(),
            )
            Row(requireNotNull(visible(p, user)), UUID(readLong(), readLong()))
        }
    }.orEmpty()

    private fun writeSongs(dir: File, row: Row, songs: List<Song>) {
        require(songs.size <= MAX_SONGS)
        val valid = songs.filter { it.belongsTo(row.playlist) }
        if (songs.isNotEmpty() && valid.isEmpty()) return
        write(row.file(dir)) {
            writeUTF(row.playlist.id)
            writeInt(valid.size)
            for (s in valid) {
                writeInt(s.index)
                writeUTF(s.name)
                writeUTF(s.src)
                writeBoolean(s.compactTags)
            }
        }
    }

    private fun Playlist.sameAccess(other: Playlist) =
        id == other.id && kind == other.kind && owner == other.owner && isPublic == other.isPublic

    // Never persist arbitrary URL parameters. Rebuild the sole supported private query exactly
    // as ServerApi.mergePlaylists does for the active user.
    private fun visible(p: Playlist, user: String): Playlist? {
        when (p.kind) {
            "server" -> if (!SERVER_ID.matches(p.id) || !p.isPublic) return null
            "user" -> if (!USER_ID.matches(p.id) || !p.isPublic && (user.isBlank() || p.owner != user)) return null
            else -> return null
        }
        val query = if (p.isPublic) "" else "?u=" + URLEncoder.encode(user, "UTF-8")
        if (p.urlQuery.isNotEmpty() && p.urlQuery != query) return null
        return p.copy(urlQuery = query)
    }

    private fun Song.belongsTo(p: Playlist): Boolean {
        if (index < 0 || urlQuery.isNotEmpty() && urlQuery != p.urlQuery) return false
        val uri = runCatching { URI(src) }.getOrNull() ?: return false
        // Only /<id>/<file>. Check the raw structure before decoding the path once, as Express
        // does. This also rejects encoded separators, traversal, and external/absolute URLs.
        if (uri.rawPath != src || !src.startsWith('/') || src.count { it == '/' } != 2) return false
        val path = uri.path
        if (!path.startsWith("/${p.id}/")) return false
        val name = path.substring(p.id.length + 2)
        return !name.startsWith('.') && name.none { it in "/\\:" || it.isISOControl() || it == '\uFFFD' } &&
            name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS
    }

    // A short versioned header binds each checksummed file to its scope and token. A damaged
    // track file is a miss for that playlist alone, including truncation at a record boundary.
    private fun <T> read(file: File, decode: DataInputStream.() -> T): T? {
        if (file.length() !in 1L..MAX_BYTES) return null
        return runCatching {
            val crc = CRC32()
            DataInputStream(CheckedInputStream(file.inputStream().buffered(), crc)).use {
                require(it.readInt() == VERSION && it.readUTF() == file.parentFile!!.name && it.readUTF() == file.name)
                val result = it.decode()
                val expected = crc.value
                require(it.readLong() == expected && it.read() == -1)
                result
            }
        }.getOrNull()
    }

    private fun write(file: File, encode: DataOutputStream.() -> Unit) {
        val dir = requireNotNull(file.parentFile)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create snapshot directory")
        val tmp = File.createTempFile("snapshot-", ".tmp", dir)
        try {
            val crc = CRC32()
            DataOutputStream(CheckedOutputStream(tmp.outputStream().buffered(), crc)).use {
                it.writeInt(VERSION)
                it.writeUTF(dir.name)
                it.writeUTF(file.name)
                it.encode()
                it.writeLong(crc.value)
            }
            if (tmp.length() > MAX_BYTES) throw IOException("Playlist snapshot too large")
            if (!tmp.renameTo(file)) {
                // Windows JVMs may reject replacing an existing name. Android uses the
                // single same-directory rename above, including when replacing a file.
                val previous = File(dir, tmp.name + ".old")
                if (File.separatorChar != '\\' || !file.isFile || !file.renameTo(previous)) {
                    throw IOException("Cannot replace playlist snapshot")
                }
                if (!tmp.renameTo(file)) {
                    previous.renameTo(file)
                    throw IOException("Cannot publish playlist snapshot")
                }
                previous.delete()
            }
        } finally {
            tmp.delete()
        }
    }

    private companion object {
        const val VERSION = 1
        const val INDEX = "index.bin"
        const val MAX_PLAYLISTS = 200
        const val MAX_SONGS = 100_000
        const val MAX_BYTES = 16L * 1024 * 1024
        val SCOPE = Regex("library-[a-f0-9]{64}")
        val SERVER_ID = Regex("music[0-9]*")
        val USER_ID = Regex("yh[A-Za-z0-9_\\-\u4e00-\u9fa5]{0,64}")
        val AUDIO_EXTENSIONS = setOf("mp3", "flac", "m4a")
    }
}
