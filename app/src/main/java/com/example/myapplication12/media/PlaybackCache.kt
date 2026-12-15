package com.example.myapplication12.media

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.CacheCapacity
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.OnlineMusic
import com.example.myapplication12.core.Playlist
import com.example.myapplication12.core.Song
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/** One live decoder, one transfer. All file/index changes go through disk, never the UI thread. */
object PlaybackCache {
    var enabled by mutableStateOf(false)
        private set
    var limitMb by mutableStateOf(CacheCapacity.DEFAULT_MB)
        private set
    var resizing by mutableStateOf(false)
        private set
    var clearing by mutableStateOf(false)
        private set
    var loading by mutableStateOf(true)
        private set
    var hasLibrary by mutableStateOf(false)
        private set
    var usingPartial by mutableStateOf(false)
        private set
    var usingLocal by mutableStateOf(false)
        private set
    var writing by mutableStateOf(false)
        private set
    private var catalog by mutableStateOf(AudioFileStore.Snapshot(emptyMap(), 0))
    val count get() = catalog.entries.values.count { !it.partial }
    val partialCount get() = catalog.entries.size - count
    val bytes get() = catalog.bytes

    private var connectivity: android.net.ConnectivityManager? = null
    private lateinit var store: AudioFileStore
    private lateinit var library: PlaylistSnapshotStore
    private lateinit var libraryDir: File
    private var libraryGeneration = 0
    // Cache maintenance belongs to the whole installation, even if the current server changes.
    private val main = Handler(Looper.getMainLooper())
    private val disk = Executors.newSingleThreadExecutor { Thread(it, "audio-cache").apply { isDaemon = true } }
    private val streams = Executors.newFixedThreadPool(2) { Thread(it, "audio-stream").apply { isDaemon = true } }

    private class Request(
        val requested: AudioIdentity, val song: Song, val url: String, val player: MediaPlayer,
        val ready: () -> Unit, val fallback: () -> Unit,
    ) {
        val session = Config.session
        @Volatile var key = requested
        @Volatile var discarded = false
        @Volatile var validated = false
        @Volatile var transfer: ProgressiveAudio? = null
        // The following fields are owned by the disk executor.
        var temp: File? = null
        var entry: AudioFileStore.Entry? = null
        var backup: AudioFileStore.Entry? = null
        var heard = false
        var complete = false
        var committed = false
        var tags: ByteArray? = null
        var lyricText: String? = null
    }
    @Volatile private var active: Request? = null

    internal fun init(context: Context) {
        if (::store.isInitialized) return
        connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        enabled = AppController.prefs.audioCacheEnabled
        limitMb = AppController.prefs.audioCacheLimitMb
        libraryDir = File(context.noBackupFilesDir, "playlist-v1")
        library = PlaylistSnapshotStore(libraryDir)
        store = AudioFileStore(File(context.cacheDir, "played-v1"), limitMb * CacheCapacity.MB)
        disk.execute {
            runCatching { store.initialize() }
            val saved = !libraryDir.listFiles().isNullOrEmpty()
            main.post { hasLibrary = saved }
            update()
        }
    }

    /** Use the same queue for restoring, saving and clearing. Never apply an old user's result. */
    internal fun restoreLibrary(done: (List<Playlist>) -> Unit) {
        val session = Config.session
        val user = OnlineMusic.userId
        val generation = libraryGeneration
        disk.execute {
            val saved = runCatching { library.read(session.base, user) }.getOrDefault(emptyList())
            main.post {
                if (session === Config.session && user == OnlineMusic.userId) {
                    done(if (generation == libraryGeneration) saved else emptyList())
                }
            }
        }
    }

    internal fun saveIndex(lists: List<Playlist>) = saveLibrary { server, user ->
        library.saveIndex(server, user, lists)
    }

    internal fun saveSongs(playlist: Playlist, songs: List<Song>) = saveLibrary { server, user ->
        library.saveSongs(server, user, playlist, songs)
    }

    private fun saveLibrary(save: (String, String) -> Unit) {
        val server = Config.BASE_URL
        val user = OnlineMusic.userId
        if (server.isEmpty() || clearing) return
        disk.execute {
            runCatching { save(server, user) }.onSuccess {
                val saved = !libraryDir.listFiles().isNullOrEmpty()
                main.post { hasLibrary = saved }
            }
        }
    }

    private fun update() {
        val next = runCatching { store.snapshot() }.getOrNull()
        main.post {
            if (next != null) catalog = next
            if (loading) {
                loading = false
                AppController.cacheAvailabilityChanged()
            }
        }
    }

    fun refresh() {
        if (!::store.isInitialized || clearing) return
        disk.execute { update() }
    }

    @JvmName("changeCacheEnabled")
    fun setEnabled(value: Boolean) {
        if (clearing || enabled == value) return
        enabled = value
        AppController.prefs.audioCacheEnabled = value
        if (!value) {
            discardActive()
            disk.execute { update() }
        } else AppController.keepCurrentLibrary()
        AppController.cacheAvailabilityChanged()
    }

    /** A smaller limit applies to finished files and the current download's reservation. */
    fun changeLimitMb(value: Int) {
        if (value <= 0 || value == limitMb || clearing || resizing || !::store.isInitialized) return
        resizing = true
        limitMb = value
        AppController.prefs.audioCacheLimitMb = value
        val limit = value * CacheCapacity.MB
        disk.execute {
            val ok = runCatching {
                store.resize(limit)
                val r = active
                val pending = r?.entry
                if (r != null && pending != null && pending.size > 0 && !r.discarded && !r.committed &&
                    !store.reserve(pending.size)) {
                    // Keep the open descriptor for the decoder, but never publish an oversized song.
                    r.discarded = true
                    r.temp?.delete()
                    main.post { if (active === r) writing = false }
                }
            }.isSuccess
            update()
            main.post {
                resizing = false
                AppController.cacheAvailabilityChanged()
                if (!ok || bytes > limit) AppController.toast("容量上限已保存，部分缓存暂时无法清理")
            }
        }
    }

    private fun discardActive() {
        writing = false
        val r = active ?: return
        r.discarded = true
        // The decoder owns an open file descriptor. Unlinking does not interrupt playback.
        disk.execute { r.temp?.delete() }
    }

    fun clear() {
        if (clearing || !::store.isInitialized) return
        clearing = true
        libraryGeneration++
        discardActive()
        disk.execute {
            val cleared = runCatching { library.clear() }.isSuccess
            val ok = runCatching { store.clear() }.getOrDefault(false) && cleared
            update()
            main.post {
                clearing = false
                if (cleared) hasLibrary = false
                AppController.libraryCleared()
                AppController.toast(if (ok) "已清除本地缓存" else "部分缓存未能清除，请重试")
            }
        }
    }

    private fun keys(song: Song, mode: String, anyQuality: Boolean): List<AudioIdentity> {
        if (song.urlQuery.isNotEmpty() && song.urlQuery != userQuery()) return emptyList()
        val key = AudioIdentity.of(Config.BASE_URL, song, mode)
        val modes = if (anyQuality || PlayerController.streamMode == "auto")
            listOf(key.mode, "auto", "lite", "original").distinct()
        else listOf(key.mode)
        // data-tags only changes how the server returns metadata. A legacy original is still an original.
        return modes.map { key.copy(mode = it, compact = if (it == "original") key.compact else true) } +
            if ("original" in modes) listOf(key.copy(compact = !key.compact, mode = "original")) else emptyList()
    }

    private fun userQuery() = "?u=" + URLEncoder.encode(OnlineMusic.userId, "UTF-8")

    fun isCached(song: Song) = hasCopy(song, PlayerController.streamMode)

    internal fun hasCopy(song: Song, mode: String): Boolean =
        enabled && !clearing && keys(song, mode, AppController.offlineQueue).any { catalog.entries[it]?.partial == false }

    internal fun canReplay(song: Song): Boolean = enabled && !clearing &&
        keys(song, PlayerController.streamMode, true).any { it in catalog.entries }

    fun isPartial(song: Song): Boolean = enabled && !clearing &&
        keys(song, PlayerController.streamMode, true).any { catalog.entries[it]?.partial == true } && !isCached(song)

    /** Recover pre-2.3 audio even when no separate playlist snapshot exists yet. */
    internal fun offlinePlaylists(): List<Playlist> {
        if (!enabled || clearing || Config.BASE_URL.isBlank()) return emptyList()
        val public = AudioIdentity.scope(Config.BASE_URL, "")
        val query = userQuery()
        val own = AudioIdentity.scope(Config.BASE_URL, query)
        val grouped = catalog.entries.values.mapNotNull { item ->
            val key = item.key
            if (key.scope != public && (key.scope != own || OnlineMusic.userId.isBlank())) return@mapNotNull null
            val parts = key.src.split('/')
            if (parts.size != 3 || parts[0].isNotEmpty() || parts[2].isBlank()) return@mapNotNull null
            val id = runCatching { java.net.URLDecoder.decode(parts[1], "UTF-8") }.getOrNull() ?: return@mapNotNull null
            if (!key.publicLibrary && !id.startsWith("yh")) return@mapNotNull null
            if (id.any { it == '/' || it == '\\' || it.isISOControl() }) return@mapNotNull null
            id to item
        }.groupBy({ it.first }, { it.second })
        return grouped.map { (id, entries) ->
            val private = entries.any { it.key.scope == own }
            val list = entries.filter { (it.key.scope == own) == private }.distinctBy { it.key.src }.sortedBy { it.name }
            val suffix = if (private) query else ""
            val songs = list.mapIndexed { i, item -> Song(i, item.name, item.key.src, suffix, item.key.compact) }
            Playlist(id, songs, "本地 · $id", kind = if (id.startsWith("yh")) "user" else "server",
                owner = if (private) OnlineMusic.userId else null, isPublic = !private, songCount = songs.size, urlQuery = suffix)
        }.sortedBy { it.id }
    }

    /** Playback is local-first. A new stream sid or rendition tag must not gate a complete copy. */
    internal fun prepare(
        song: Song, mode: String, url: String, player: MediaPlayer, ready: () -> Unit, fallback: () -> Unit,
    ): Boolean {
        if (!enabled || clearing || !::store.isInitialized) return false
        val offline = AppController.offlineQueue || networkMissing()
        val preferred = keys(song, mode, offline)
        if (preferred.isEmpty()) return false
        val alternatives = keys(song, mode, true)
        val r = Request(preferred.first(), song, url, player, ready, fallback)
        active = r
        disk.execute {
            if (active !== r) return@execute
            val item = preferred.firstNotNullOfOrNull { key -> store.find(key)?.takeUnless { it.partial } }
            val other = alternatives.mapNotNull(store::find)
            r.backup = other.firstOrNull { !it.partial } ?: other.maxByOrNull { it.size }
            if (item == null) {
                val prefix = r.backup
                if (offline && prefix != null) local(r, prefix) else begin(r)
                return@execute
            }
            val age = System.currentTimeMillis() - store.validatedAt(item.key)
            if (offline || (song.urlQuery.isEmpty() && age in 0 until 6 * 3600_000L)) {
                local(r, item)
                return@execute
            }
            // A private list with a live server must still respect explicit access revocations.
            // A transient failure never destroys a previously authorized local file.
            streams.execute {
                if (active === r) {
                    val check = validate(url, item)
                    disk.execute {
                        if (active === r) when (check) {
                            Validation.SAME -> { store.markValidated(item.key); local(r, item) }
                            Validation.OFFLINE -> local(r, item)
                            Validation.CHANGED -> if (item.key.mode == "original" && mode == "original") begin(r)
                                else local(r, item)
                            Validation.DENIED -> { store.remove(item.key); update(); fail(r) }
                        }
                    }
                }
            }
        }
        return true
    }

    private fun networkMissing() = runCatching { connectivity?.activeNetwork == null && connectivity != null }
        .getOrDefault(false)

    private enum class Validation { SAME, CHANGED, OFFLINE, DENIED }
    private fun validate(url: String, e: AudioFileStore.Entry): Validation {
        var http: HttpURLConnection? = null
        return try {
            http = URL(url).openConnection() as HttpURLConnection
            http.requestMethod = "HEAD"
            http.useCaches = false
            http.instanceFollowRedirects = false
            http.connectTimeout = 1800
            http.readTimeout = 2500
            http.setRequestProperty("Accept-Encoding", "identity")
            if (e.etag != null) http.setRequestProperty("If-None-Match", e.etag)
            val status = http.responseCode
            if (status in 200..299 && http.getHeaderField("Cache-Control")?.contains("no-store", true) == true)
                return Validation.DENIED
            when (status) {
                304 -> if (e.etag != null) Validation.SAME else Validation.CHANGED
                200 -> if (e.etag != null && e.etag == http.getHeaderField("ETag") &&
                    e.size == http.getHeaderField("Content-Length")?.toLongOrNull()) Validation.SAME
                    else Validation.CHANGED
                401, 403, 404, 410 -> Validation.DENIED
                else -> Validation.OFFLINE
            }
        } catch (_: Exception) { Validation.OFFLINE }
        finally { http?.disconnect() }
    }

    private fun local(r: Request, item: AudioFileStore.Entry) {
        if (active !== r) return
        if (r.discarded) return fail(r)
        val stream = runCatching { store.open(item) }.getOrNull()
        if (stream == null) {
            r.backup = null
            update()
            begin(r)
            return
        }
        r.key = item.key
        r.validated = true
        r.committed = true
        main.post {
            stream.use {
                if (active !== r) return@post
                if (r.discarded) return@post fail(r)
                try {
                    r.player.setDataSource(it.fd)
                    usingLocal = true
                    usingPartial = item.partial
                    writing = false
                    r.ready()
                } catch (_: Exception) { invalidate(); fail(r) }
            }
        }
    }

    private fun begin(r: Request) {
        if (active !== r) return
        if (r.discarded) return fail(r)
        val file = runCatching { store.temp() }.getOrNull() ?: return fail(r)
        r.temp = file
        val space = runCatching { file.parentFile?.usableSpace }.getOrNull() ?: 0L
        val available = (space - 32L * 1024 * 1024).coerceAtMost(store.limit)
        if (available <= 0) return fail(r)
        val source = ProgressiveAudio(r.url, file, available,
            onReady = { size, etag ->
                disk.execute {
                    if (active === r) {
                        r.validated = true
                        if (!r.discarded && (size < 0 || store.reserve(size))) {
                            r.entry = AudioFileStore.Entry(r.key, r.song.name, size, etag)
                        } else {
                            r.discarded = true
                            file.delete()
                            main.post { if (active === r) writing = false }
                        }
                        update()
                        main.post { bind(r, size) }
                    }
                }
            },
            onComplete = {
                disk.execute {
                    r.complete = true
                    commitIfReady(r)
                }
            },
            onFailure = {
                disk.execute {
                    if (active === r) {
                        val other = r.backup
                        if (!r.validated && other != null && !r.discarded) {
                            file.delete()
                            local(r, other)
                        } else fail(r)
                    }
                }
            },
        )
        r.transfer = source
        if (active !== r) { source.close(); file.delete(); return }
        main.post {
            if (active === r && !r.discarded) {
                writing = true
                sampleSize(r)
            }
        }
        streams.execute {
            if (active === r) source.run()
            if (r.discarded) disk.execute { file.delete() }
        }
    }

    private fun sampleSize(r: Request) {
        main.postDelayed({
            if (active === r && writing) {
                disk.execute { update() }
                sampleSize(r)
            }
        }, 1500L)
    }

    private fun bind(r: Request, size: Long) {
        if (active !== r) return
        val source = r.transfer ?: return
        try {
            r.player.setDataSource(object : MediaDataSource() {
                override fun getSize() = if (size > 0) size else source.completedSize
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
                    source.readAt(position, buffer, offset, size)
                override fun close() = source.close()
            })
            r.ready()
        } catch (_: Exception) { fail(r) }
    }

    internal fun started() {
        val r = active ?: return
        disk.execute {
            r.heard = true
            commitIfReady(r)
        }
    }

    private fun commitIfReady(r: Request) {
        if (!r.heard || !r.complete || r.committed) return
        val file = r.temp ?: return
        val entry = r.entry
        if (entry != null && !r.discarded) {
            val received = r.transfer?.completedSize ?: -1L
            val actual = if (entry.size < 0) entry.copy(size = received) else entry
            r.committed = received == actual.size && runCatching { store.publish(file, actual) }.getOrDefault(false)
            if (r.committed) persistMetadata(r)
        }
        r.tags = null
        r.lyricText = null
        file.delete()
        update()
        main.post { if (active === r) writing = false }
    }

    // Identity is the same song even if restoring a playlist changed its displayed index.
    private fun forSong(song: Song): Request? = active?.takeIf {
        !it.discarded && it.session === Config.session && it.song.src == song.src && it.song.urlQuery == song.urlQuery
    }

    /** Called on a metadata worker. Lyrics are identical across a song's cached audio qualities. */
    internal fun cachedMetadata(song: Song): Pair<ByteArray?, String?> {
        val r = forSong(song) ?: return null to null
        val key = r.key
        val text = store.readLyrics(key) ?: listOf("auto", "lite", "original")
            .filter { it != key.mode }.firstNotNullOfOrNull { store.readLyrics(key.copy(mode = it)) }
        return store.readTags(key) to text
    }

    internal fun originalPrefix(song: Song): ByteArray? {
        val r = forSong(song) ?: return null
        val original = r.key.copy(mode = "original")
        return store.readPrefix(original, Config.METADATA_RANGE_BYTES)
            ?: store.readPrefix(original.copy(compact = !original.compact), Config.METADATA_RANGE_BYTES)
    }

    internal fun rememberMetadata(song: Song, raw: ByteArray?, lyrics: String?) {
        val r = forSong(song) ?: return
        if (raw == null && lyrics.isNullOrBlank()) return
        disk.execute {
            if (active !== r || r.discarded) return@execute
            if (raw != null && raw.size in 1..Config.METADATA_RANGE_BYTES) r.tags = raw
            if (!lyrics.isNullOrBlank()) r.lyricText = lyrics
            if (r.committed) {
                persistMetadata(r)
                r.tags = null
                r.lyricText = null
                update()
            }
        }
    }

    private fun persistMetadata(r: Request) {
        r.lyricText?.let { text -> runCatching { store.writeLyrics(r.key, text) } }
        r.tags?.let { data -> runCatching { store.writeTags(r.key, data) } }
    }

    private fun fail(r: Request) {
        main.post { if (active === r) r.fallback() }
    }

    internal val attached get() = active != null
    internal fun invalidate() {
        val r = active ?: return
        r.discarded = true
        disk.execute { store.remove(r.key); update() }
    }

    internal fun release() {
        val r = active ?: return
        active = null
        usingLocal = false
        usingPartial = false
        writing = false
        val source = r.transfer
        source?.close()
        disk.execute {
            // A fast song change can race the last write or the player's start callback.
            val entry = r.entry
            val file = r.temp
            if (!r.discarded && !r.committed && r.heard && entry != null && source != null && file != null) {
                if (source.completedSize > 0) {
                    r.complete = true
                    commitIfReady(r)
                } else runCatching {
                    if (store.publishPrefix(file, entry, source.contiguousBytes)) {
                        persistMetadata(r)
                    }
                }
            }
            r.temp?.delete()
            update()
        }
    }
}
