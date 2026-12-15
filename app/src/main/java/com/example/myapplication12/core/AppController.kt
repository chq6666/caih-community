package com.example.myapplication12.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.example.myapplication12.media.CoverArt
import com.example.myapplication12.media.LrcParser
import com.example.myapplication12.media.PlaybackService
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.media.PlaybackCache
import com.example.myapplication12.media.SongMetadata
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.ListenTogether
import com.example.myapplication12.net.PlaylistApi
import com.example.myapplication12.net.ServerApi
import java.net.URLEncoder

/**
 * 界面与数据之间的总协调者，等价于 index.html 里那几个 IIFE 做的事：
 *   · 歌单探测/加载（网页是写死的 select，这里改成按 music/music1/... 探测）
 *   · 播放时一次性拉封面 + 歌词（1MB Range + jsmediatags → 这里用 TagReader）
 *   · 一起听（WebSocket 同步状态）
 *   · 分享链接（?p=&s=&t=&r=）与 URL 参数处理
 *   · 深色模式 / 歌单记忆（localStorage → SharedPreferences）
 */
object AppController {

    /** 跟随收敛的间隔与上限：约 7 秒内把“远端要求播放”这件事落实到位 */
    private const val CONVERGE_DELAY_MS = 700L
    private const val MAX_FOLLOW_ATTEMPTS = 10

    /** Leave the initial connection to playback. Compact responses and saved metadata need no long delay. */
    private const val METADATA_DELAY_MS = 350L

    lateinit var prefs: Prefs
        private set

    private var appContext: Context? = null

    // ---------------- 歌单 ----------------
    var playlists by mutableStateOf<List<Playlist>>(emptyList())
        private set

    var selectedPlaylistId by mutableStateOf<String?>(null)
        private set

    var scanning by mutableStateOf(false)
        private set

    var scanHint by mutableStateOf("")

    // ---------------- 界面状态 ----------------
    var serverAddress by mutableStateOf(Config.defaultServer)
        private set
    var serverSheetOpen by mutableStateOf(false)

    var darkMode by mutableStateOf(false)
        private set

    var songSheetOpen by mutableStateOf(false)

    var listenSheetOpen by mutableStateOf(false)

    var shareSheetOpen by mutableStateOf(false)

    var diagSheetOpen by mutableStateOf(false)

    var onlineSheetOpen by mutableStateOf(false)

    var shareLink by mutableStateOf("")

    var searchQuery by mutableStateOf("")

    var sheetSearchQuery by mutableStateOf("")

    var coverBitmap by mutableStateOf<android.graphics.Bitmap?>(null)
        private set

    var coverImage by mutableStateOf<ImageBitmap?>(null)
        private set

    /** 没有封面时用的占位图（通知栏/锁屏/APP 共用） */
    var placeholderImage by mutableStateOf<ImageBitmap?>(null)
        private set

    val coverForDisplay: ImageBitmap? get() = coverImage ?: placeholderImage

    var lyrics by mutableStateOf<List<LyricsLine>>(emptyList())
        private set

    var plainLyrics by mutableStateOf<String?>(null)
        private set
    var lyricMessage by mutableStateOf("")
        private set
    var lyricsLoading by mutableStateOf(false)
        private set

    /** 邀请链接里带的房间码，用来预填一起听面板 */
    var pendingRoomCode by mutableStateOf<String?>(null)

    /**
     * 歌词偏移（秒）：正数=歌词提前，负数=歌词延后。
     * 设备输出延迟（尤其蓝牙）或歌词版本不匹配时，用户自己就能校到严丝合缝。
     */
    var lyricOffsetSec by mutableStateOf(0f)
        private set

    /** 界面上是否显示歌词对齐信息（点“歌词”标题切换） */
    var showLyricDebug by mutableStateOf(false)

    private val tagCache = android.util.LruCache<String, AudioTags>(12)
    @Volatile private var metaRequestId = 0
    private var playlistRequestId = 0
    var loadingPlaylistId by mutableStateOf<String?>(null)
        private set
    private var pendingDeepLink: DeepLink? = null

    // ---------------- 一起听：跟随远端状态（本轮修复的核心） ----------------

    /** 最近一次应用的远端状态时间戳（服务端 relay 时打的 ts）：迟到的旧状态不许覆盖新意图 */
    private var lastRemoteTs = 0L
    private var lastSeekAt = -10000L
    private var refreshedSong: String? = null

    /** 最近一条远端状态：收敛重试按它重算，而不是拿当初那份可能已经过期的快照 */
    private var latestRemote: RemoteState? = null

    /** 跟随远端的代数：用户一动手 / 离开房间就 +1，作废所有在途的跟随重试 */
    private var followGeneration = 0
    private var followAttempts = 0
    private var followPending = false

    /** 正在为远端状态补加载歌单，避免重复触发 */
    private var remoteApplyInFlight = false

    /** 同一条“序号超出歌单”的提示只弹一次，避免刷屏 */
    private var lastRangeHintKey: String? = null

    class DeepLink(
        val playlistId: String?,
        val song: String?,
        val timeSec: Double,
        val rate: Float?,
        val room: String?,
    )

    // ------------------------------------------------------------------ 初始化

    fun init(context: Context) {
        if (appContext != null) return
        val ctx = context.applicationContext
        appContext = ctx
        Diag.init(ctx)
        prefs = Prefs(ctx)
        serverAddress = prefs.server?.let(ServerAddress::parse) ?: Config.defaultServer
        Config.select(serverAddress)
        darkMode = prefs.darkMode
        lyricOffsetSec = prefs.lyricOffsetSec
        Diag.log("APP", "AppController.init dark=$darkMode 歌词偏移=${lyricOffsetSec}s")

        PlayerController.init(ctx)
        PlayerController.listener = object : PlayerController.Listener {
            override fun onSongChanged(index: Int, song: Song) {
                // 一加载歌曲就让前台服务起来（保活 + 通知栏控制）
                PlaybackService.ensure(ctx)
                loadMetadata(song)
            }

            override fun onPlayStateChanged(playing: Boolean) {
                if (playing) PlaybackService.ensure(ctx)
                if (ListenTogether.connected && !ListenTogether.modern) {
                    MainThread.postDelayed(300) { ListenTogether.pushStateNow() }
                } else if (playing && ListenTogether.isController) {
                    ListenTogether.pushStateNow(pulse = true)
                }
            }

            override fun onError(message: String) {
                toast(message)
            }
        }

        placeholderImage = CoverArt.placeholderBitmap(ctx).asImageBitmap()

        ListenTogether.stateProvider = {
            val song = PlayerController.currentSong
            if (song == null || !PlayerController.hasPlayer || song.urlQuery.isNotEmpty()) null else RemoteState(
                song = song.fileName,
                playlistId = selectedPlaylistId,
                index = PlayerController.currentIndex,
                time = PlayerController.positionSec,
                // 广播出去的是“播放意图”而不是解码器此刻的状态：
                // 切歌/prepare 期间 isPlaying 是 false，推给对端就会被当成“暂停”（网页端会直接 pause）。
                playing = PlayerController.isPlaying || PlayerController.playIntent,
                loading = !PlayerController.isPlaying || PlayerController.isBuffering,
                rate = PlayerController.rate,
                ts = System.currentTimeMillis(),
            )
        }
        ListenTogether.onRemoteState = { applyRemoteState(it) }
        ListenTogether.onToast = { toast(it) }
        ListenTogether.readyForPulse = { PlayerController.isPlaying && !PlayerController.isBuffering }
        ListenTogether.onRoomClosed = { cancelRemoteFollow() }
        PlayerController.canAutoAdvance = {
            (!offlineQueue || (PlaybackCache.enabled && PlayerController.songs.any(PlaybackCache::canReplay))) &&
                (!ListenTogether.connected || !ListenTogether.modern || ListenTogether.isController)
        }
        PlayerController.onAutoAdvance = {
            cancelRemoteFollow()
            ListenTogether.pushStateSoon(force = true)
        }
        PlayerController.pendingRoomPosition = { song ->
            latestRemote?.takeIf {
                it.explicit && it.playlistId == selectedPlaylistId &&
                    (if (it.song.isNotBlank()) it.song == song.fileName else it.index == song.index)
            }?.let { remoteTargetTime(it) }
        }
        PlayerController.onBufferRecovered = {
            if (ListenTogether.isController) ListenTogether.pushStateNow(pulse = true)
            else if (latestRemote != null && PlayerController.playIntent) applyLatestRemote()
        }
        ListenTogether.onJoined = {
            cancelRemoteFollow()
            pendingRoomCode = null
            // 换了房间（或重连重进）后，新房间那条状态的时间戳可能比上一个房间旧，
            // 不清掉会让它被“迟到旧状态”规则误伤 —— 进房间的第一条状态必须被接受。
            lastRemoteTs = 0L
        }
        startServerSession()
    }

    private fun startServerSession() {
        OnlineMusic.init()
        ListenTogether.setLocalUserId(OnlineMusic.userId)
        if (serverAddress.isNotBlank()) rescan()
    }

    /** Only a user action may change the server. Never trust a host in an incoming invite. */
    fun switchServer(raw: String): Boolean {
        val base = if (raw.isEmpty() && Config.defaultServer.isEmpty()) "" else
            ServerAddress.parse(raw) ?: return false
        serverSheetOpen = false
        if (base == serverAddress) return true
        ListenTogether.leave()
        PlayerController.release()
        PlayerController.setPlaylist(emptyList())
        appContext?.let { PlaybackService.stop(it) }
        clearMetadata()
        tagCache.evictAll()
        playlistRequestId++
        loadingPlaylistId = null
        selectedPlaylistId = null
        playlists = emptyList()
        offlineLibrary = false
        savedLibrary = emptyList()
        fallbackId = null
        scanSequence++
        scanning = false
        scanHint = ""
        searchQuery = ""
        sheetSearchQuery = ""
        pendingRoomCode = null
        pendingDeepLink = null
        shareLink = ""
        listenSheetOpen = false
        songSheetOpen = false
        onlineSheetOpen = false
        shareSheetOpen = false
        diagSheetOpen = false
        prefs.server = base.takeUnless { it == Config.defaultServer }
        Config.select(base)
        serverAddress = base
        startServerSession()
        return true
    }

    fun toggleDarkMode() {
        darkMode = !darkMode
        prefs.darkMode = darkMode
    }

    // ------------------------------------------------------------------ 歌单探测

    /** Stop using the previous owner's private queue even if the new scan times out. */
    internal fun libraryUserChanged() {
        scanSequence++
        scanning = false
        fallbackId = null
        savedLibrary = emptyList()
        playlists = playlists.filter { it.urlQuery.isEmpty() }
        if (loadingPlaylistId != null) {
            playlistRequestId++
            loadingPlaylistId = null
            remoteApplyInFlight = false
        }
        if (PlayerController.currentSong?.urlQuery?.isNotEmpty() == true) {
            PlayerController.release()
            PlayerController.setPlaylist(emptyList())
            selectedPlaylistId = null
            appContext?.let { PlaybackService.stop(it) }
            clearMetadata()
        }
        tagCache.evictAll()
        rescan()
    }

    internal var offlineLibrary by mutableStateOf(false)
        private set
    private var fallbackId by mutableStateOf<String?>(null)
    internal val offlineQueue get() = offlineLibrary || (fallbackId != null && fallbackId == selectedPlaylistId)
    private var savedLibrary = emptyList<Playlist>()
    private var scanSequence = 0

    private fun offlineHint() = if (playlists.isEmpty()) "暂时无法连接服务器，本机还没有歌单记录"
        else "当前离线 · 已恢复本机歌单，联网后可重新扫描"

    internal fun keepCurrentLibrary() {
        if (offlineLibrary || playlists.isEmpty()) return
        savedLibrary = playlists
        PlaybackCache.saveIndex(playlists)
        val selected = playlists.firstOrNull { it.id == selectedPlaylistId } ?: return
        if (selected.songs.isNotEmpty()) PlaybackCache.saveSongs(selected, selected.songs)
    }

    internal fun libraryCleared() {
        savedLibrary = emptyList()
        tagCache.evictAll()
        cacheAvailabilityChanged()
    }

    fun cacheAvailabilityChanged() {
        if (!offlineLibrary) return
        playlists = LibraryRecovery.offline(savedLibrary, PlaybackCache.offlinePlaylists())
        scanHint = offlineHint()
        val player = PlayerController
        val current = player.currentSong
        val selected = playlists.firstOrNull { it.id == selectedPlaylistId }
        if (current != null && player.hasPlayer) {
            // Keep the decoder alive when clearing the current file or changing capacity.
            val list = selected?.songs.orEmpty()
            val retained = list.indexOfFirst { it.url == current.url }
            if (retained >= 0) player.setPlaylist(list, retained)
            else player.setPlaylist(listOf(current.copy(index = 0)), 0)
            return
        }
        val target = selected ?: playlists.firstOrNull { it.id == prefs.selectedPlaylist && it.songs.isNotEmpty() }
            ?: playlists.firstOrNull { it.songs.any(PlaybackCache::canReplay) }
            ?: playlists.firstOrNull { it.songs.isNotEmpty() } ?: playlists.firstOrNull()
        if (target == null) {
            selectedPlaylistId = null
            player.setPlaylist(emptyList())
            clearMetadata()
        } else showSongs(target, target.songs, local = true)
    }

    private fun showSongs(playlist: Playlist, songs: List<Song>, local: Boolean) {
        val player = PlayerController
        val current = player.currentSong
        val retained = if (playlist.id == selectedPlaylistId && current != null)
            songs.indexOfFirst { it.url == current.url } else -1
        if (retained < 0) clearMetadata()
        selectedPlaylistId = playlist.id
        player.playlistLabel = playlist.name
        val initial = if (local && !player.hasPlayer && (retained < 0 || !PlaybackCache.canReplay(songs[retained])))
            songs.indexOfFirst(PlaybackCache::canReplay) else -1
        player.setPlaylist(songs, retained, initial.coerceAtLeast(0))
    }

    fun rescan() {
        if (scanning || serverAddress.isBlank()) return
        val sequence = ++scanSequence
        val requestAtStart = playlistRequestId
        scanning = true
        scanHint = "正在探测歌单…"
        // Show the last successful directory and track lists before starting either HTTP request.
        PlaybackCache.restoreLibrary { saved ->
            if (sequence != scanSequence) return@restoreLibrary
            if (playlists.isEmpty() && loadingPlaylistId == null && playlistRequestId == requestAtStart) {
                savedLibrary = saved
                if (saved.isNotEmpty() || PlaybackCache.offlinePlaylists().isNotEmpty()) {
                    offlineLibrary = true
                    cacheAvailabilityChanged()
                    scanHint = "已恢复本机歌单 · 正在连接服务器"
                }
            }
            val timeout = if (playlists.isEmpty()) 10000 else 3500
            Worker.run {
                val index = ServerApi.fetchPlaylistsIndex(timeout)
                val result = if (index == null) PlaylistApi.discover(timeoutMs = timeout) else null
                MainThread.post {
                    if (sequence != scanSequence) return@post
                    scanning = false
                    val old = if (playlists.isNotEmpty()) playlists else saved
                    val fresh = ServerApi.mergePlaylists(result?.playlists.orEmpty(), index, OnlineMusic.userId)
                    offlineLibrary = index == null && fresh.isEmpty() &&
                        (old.isNotEmpty() || result?.stopReason == StopReason.REQUEST_FAILED)
                    if (offlineLibrary) {
                        if (savedLibrary.isEmpty()) savedLibrary = old
                        playlists = LibraryRecovery.offline(savedLibrary, PlaybackCache.offlinePlaylists())
                        scanHint = offlineHint()
                    } else {
                        playlists = LibraryRecovery.merge(fresh, old, authoritative = index != null)
                        savedLibrary = playlists
                        // Keep the index small. Existing track files survive a successful index refresh.
                        PlaybackCache.saveIndex(if (index != null) fresh else playlists)
                        scanHint = if (index == null && playlists.size > fresh.size) "部分歌单暂用本机记录"
                            else "已加载 ${playlists.size} 个歌单"
                    }
                    val link = pendingDeepLink
                    pendingDeepLink = null
                    if (link?.playlistId != null) {
                        openSharedSong(link)
                    } else if (requestAtStart == playlistRequestId && loadingPlaylistId == null) {
                        val previous = selectedPlaylistId ?: prefs.selectedPlaylist
                        val target = playlists.firstOrNull { it.id == previous } ?: playlists.firstOrNull()
                        when {
                            offlineLibrary -> cacheAvailabilityChanged()
                            target != null -> loadPlaylist(target.id)
                            else -> {
                                selectedPlaylistId = null
                                PlayerController.setPlaylist(emptyList())
                                clearMetadata()
                                scanHint += "（没有可用歌单）"
                            }
                        }
                    }
                    handleRoom(link?.room)
                }
            }
        }
    }

    fun refreshPlaylistsMeta() {
        val sequence = scanSequence
        Worker.run {
            val index = ServerApi.fetchPlaylistsIndex() ?: return@run
            MainThread.post {
                if (sequence != scanSequence) return@post
                val fresh = ServerApi.mergePlaylists(emptyList(), index, OnlineMusic.userId)
                playlists = LibraryRecovery.merge(fresh, playlists, authoritative = true)
                savedLibrary = playlists
                PlaybackCache.saveIndex(fresh)
            }
        }
    }

    fun selectPlaylist(id: String) {
        cancelRemoteFollow()
        loadPlaylist(id)
    }

    fun refreshCurrentPlaylist(id: String) {
        if (selectedPlaylistId == id && loadingPlaylistId == null) loadPlaylist(id)
    }

    private fun loadPlaylist(
        id: String,
        fromRoom: Boolean = false,
        onFailed: (() -> Unit)? = null,
        onLoaded: (() -> Unit)? = null,
    ) {
        val request = ++playlistRequestId
        val playlist = playlists.firstOrNull { it.id == id } ?: Playlist(id, emptyList())
        val cached = playlist.songs.ifEmpty {
            // Upgrade path for a 2.2 user who has audio files but no saved track list yet.
            PlaybackCache.offlinePlaylists().firstOrNull { it.id == id && it.urlQuery == playlist.urlQuery }
                ?.songs.orEmpty()
        }
        if (offlineLibrary && cached.isNotEmpty() && !fromRoom) {
            loadingPlaylistId = null
            remoteApplyInFlight = false
            prefs.selectedPlaylist = id
            showSongs(playlist, cached, local = true)
            onLoaded?.invoke()
            return
        }
        loadingPlaylistId = id
        remoteApplyInFlight = fromRoom
        if (!fromRoom && cached.isNotEmpty() && selectedPlaylistId != id && onLoaded == null) {
            showSongs(playlist, cached, local = false)
        }
        Worker.run {
            val result = PlaylistApi.requestSongs(id, if (cached.isEmpty()) 12000 else 3500, playlist.urlQuery)
            MainThread.post {
                if (request != playlistRequestId) return@post
                loadingPlaylistId = null
                remoteApplyInFlight = false
                val entry = playlists.firstOrNull { it.id == id }
                if (entry != null && !LibraryRecovery.sameAccess(playlist, entry)) {
                    onFailed?.invoke()
                    return@post
                }
                val live = result.songs
                val songs = live ?: cached.takeIf { it.isNotEmpty() && !result.denied }
                if (songs == null) {
                    if (result.denied && entry != null) {
                        rememberSongs(entry, emptyList())
                        if (selectedPlaylistId == id) showSongs(entry, emptyList(), local = false)
                    }
                    toast("歌单 $id 加载失败")
                    onFailed?.invoke()
                    return@post
                }
                if (live != null) {
                    fallbackId = null
                    if (entry != null) rememberSongs(entry, live)
                } else {
                    fallbackId = id
                    playlists = playlists.map { if (it.id == id) it.copy(songs = songs) else it }
                    scanHint = "曲目列表请求失败 · 已恢复本机歌单"
                }
                if (!fromRoom) prefs.selectedPlaylist = id
                showSongs(entry ?: playlist, songs, local = offlineLibrary || live == null)
                onLoaded?.invoke()
            }
        }
    }

    private fun rememberSongs(entry: Playlist, songs: List<Song>) {
        playlists = playlists.map { if (it.id == entry.id) it.copy(songs = songs, songCount = songs.size) else it }
        savedLibrary = playlists
        PlaybackCache.saveSongs(entry, songs)
    }

    // ------------------------------------------------------------------ 播放

    /** 用户（或分享深链）触发的切歌：作废在途的“跟随远端”重试，免得跟用户抢 */
    fun playSongAt(index: Int, timeSec: Double = 0.0, autoplay: Boolean = true) {
        cancelRemoteFollow()
        startSong(index, timeSec, autoplay, reason = "user")
    }

    /** 一起听跟随远端切歌（不取消跟随，日志里也看得出是被对端带动的） */
    private fun playRemoteSong(index: Int, timeSec: Double, autoplay: Boolean) {
        startSong(index, timeSec, autoplay, reason = PlayerController.REASON_REMOTE)
    }

    private fun startSong(index: Int, timeSec: Double, autoplay: Boolean, reason: String) {
        if (timeSec > 0.05) {
            PlayerController.playAt(index, timeSec, autoplay, reason = reason)
        } else {
            PlayerController.play(index, autoplay = autoplay, reason = reason)
        }
        if (reason != PlayerController.REASON_REMOTE) ListenTogether.pushStateSoon(force = true)
    }

    fun findSongIndex(name: String?): Int {
        if (name.isNullOrBlank()) return -1
        val target = name.trim().lowercase()
        val songs = PlayerController.songs
        songs.forEachIndexed { i, s -> if (s.name.trim().lowercase() == target) return i }
        songs.forEachIndexed { i, s ->
            if (s.baseName.lowercase() == target) return i
        }
        return -1
    }

    /** 用户主动操作（按钮/拖动）→ 停止跟随后广播一起听状态（250ms 去抖，强制发出） */
    fun onUserTransportAction() {
        cancelRemoteFollow()
        ListenTogether.pushStateSoon(force = true)
    }

    // ------------------------------------------------------------------ 元数据

    private fun clearMetadata() {
        metaRequestId++
        coverBitmap = null
        coverImage = null
        lyrics = emptyList()
        plainLyrics = null
        lyricMessage = ""
        lyricsLoading = false
    }

    fun retryLyrics() {
        val song = PlayerController.currentSong ?: return
        if (!lyricsLoading) loadMetadata(song, force = true)
    }

    fun useMatchedLyrics(song: Song, text: String) {
        if (song.url != PlayerController.currentSong?.url) return
        val timed = LrcParser.parse(text)
        val plain = if (timed.isEmpty()) LrcParser.plainText(text) else null
        if (timed.isEmpty() && plain == null) return
        metaRequestId++
        lyrics = timed
        plainLyrics = plain
        lyricsLoading = false
        lyricMessage = ""
        tagCache.put(song.tagUrl, AudioTags(tagCache.get(song.tagUrl)?.cover, text))
        PlaybackCache.rememberMetadata(song, null, text)
        PlayerController.onAnyStateChange?.invoke()
    }

    private fun loadMetadata(song: Song, force: Boolean = false) {
        if (force) metaRequestId++ else clearMetadata()
        val reqId = metaRequestId
        val url = song.tagUrl
        val id = selectedPlaylistId
        val memory = tagCache.get(url)
        lyricsLoading = true
        lyricMessage = ""
        val delay = if (force || memory?.lyrics != null || PlaybackCache.canReplay(song)) 0L else METADATA_DELAY_MS
        MainThread.postDelayed(delay) {
            if (reqId != metaRequestId) return@postDelayed
            Worker.run {
                val result = runCatching {
                    SongMetadata.load(song, id, memory, force,
                        current = { reqId == metaRequestId },
                        cached = { PlaybackCache.cachedMetadata(song) },
                        prefix = { PlaybackCache.originalPrefix(song) },
                    )
                }.getOrElse { error ->
                    Diag.log("LYRIC", "读取失败 ${error.javaClass.simpleName}")
                    MainThread.post {
                        if (reqId == metaRequestId) {
                            lyricsLoading = false
                            lyricMessage = "歌词读取失败，请重试"
                        }
                    }
                    return@run
                }
                if (reqId != metaRequestId) return@run
                val tags = result.tags
                Diag.log("LYRIC", "来源=${result.source} 时间行=${result.lines.size} 纯文本=${result.plain != null} 请求异常=${result.requestFailed}")
                val bitmap = tags.cover?.let { data ->
                    try {
                        // A small compressed tag can still contain a very large image.
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
                        if (opts.outWidth <= 0 || opts.outHeight <= 0) return@let null
                        opts.inJustDecodeBounds = false
                        opts.inSampleSize = 1
                        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1024) {
                            opts.inSampleSize *= 2
                        }
                        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
                    } catch (_: Throwable) {
                        null
                    }
                }
                MainThread.post {
                    if (reqId != metaRequestId) return@post
                    if (bitmap != null || !force) {
                        coverBitmap = bitmap
                        coverImage = bitmap?.asImageBitmap()
                    }
                    lyrics = result.lines
                    plainLyrics = result.plain
                    lyricsLoading = false
                    lyricMessage = when {
                        tags.lyrics != null -> ""
                        result.requestFailed -> "歌词暂时未能加载"
                        else -> "这首歌没有可用的内嵌或同名歌词"
                    }
                    // Never let a failed response become a permanent cache hit.
                    if (tags.lyrics != null || tags.cover != null) tagCache.put(url, tags)
                    val saveText = tags.lyrics.takeUnless { result.source == "saved" }
                    PlaybackCache.rememberMetadata(song, result.bytesToSave, saveText)
                    PlayerController.onAnyStateChange?.invoke()
                }
            }
        }
    }

    /** 通知栏/锁屏显示“当前这一句歌词”（没有歌词的歌曲返回 null） */
    fun currentLyricLine(): String? =
        LrcParser.activeLineText(lyrics, PlayerController.positionSec + lyricOffsetSec)

    // ------------------------------------------------------------------ 歌词对齐 / 诊断

    fun adjustLyricOffset(deltaSec: Float) {
        val next = (lyricOffsetSec + deltaSec).coerceIn(-10f, 10f)
        lyricOffsetSec = (Math.round(next * 10f) / 10f)
        prefs.lyricOffsetSec = lyricOffsetSec
        Diag.log("LYRIC", "偏移调整为 ${lyricOffsetSec}s")
    }

    fun resetLyricOffset() {
        lyricOffsetSec = 0f
        prefs.lyricOffsetSec = 0f
        Diag.log("LYRIC", "偏移重置为 0（当前歌：${PlayerController.currentSong?.name}）")
    }

    /** 当前歌词对齐信息（点“歌词”标题切换显示） */
    fun lyricDebugText(): String {
        val lines = lyrics
        if (lines.isEmpty()) return "无歌词"
        val pos = PlayerController.positionSec
        val idx = LrcParser.activeIndexOrNone(lines, pos + lyricOffsetSec)
        if (idx < 0) {
            return "进度 ${LrcParser.formatTime(pos)}  ·  偏移 ${"%+.1f".format(lyricOffsetSec)}s  ·  " +
                "前奏中（首句 @ ${LrcParser.formatTime(lines[0].timeSec)}）"
        }
        val line = lines[idx]
        return "进度 ${LrcParser.formatTime(pos)}  ·  偏移 ${"%+.1f".format(lyricOffsetSec)}s  ·  " +
            "第 ${idx + 1}/${lines.size} 行 @ ${LrcParser.formatTime(line.timeSec)}"
    }

    fun diagText(): String = Diag.readFile()

    fun diagPath(): String = Diag.filePath() ?: "-"

    fun clearDiag() = Diag.clear()

    // ------------------------------------------------------------------ 分享

    fun buildShareLink(): String {
        val params = StringBuilder()
        fun add(key: String, value: String) {
            if (params.isNotEmpty()) params.append('&')
            params.append(key).append('=').append(URLEncoder.encode(value, "UTF-8"))
        }
        selectedPlaylistId?.let { add("p", it) }
        PlayerController.currentSong?.let { if (it.name.isNotBlank()) add("s", it.name) }
        val t = PlayerController.positionSec.toInt()
        if (t > 0) add("t", t.toString())
        val r = PlayerController.rate
        if (Math.abs(r - 1f) > 0.001f) add("r", String.format(java.util.Locale.US, "%.2f", r))
        return "${Config.BASE_URL}/?$params"
    }

    fun buildInviteLink(): String {
        val room = ListenTogether.roomId ?: return Config.BASE_URL
        val playlist = selectedPlaylistId?.let { "&p=${URLEncoder.encode(it, "UTF-8")}" } ?: ""
        return "${Config.BASE_URL}/?room=$room$playlist"
    }

    fun openShareSheet() {
        shareLink = buildShareLink()
        shareSheetOpen = true
    }

    fun copyToClipboard(text: String, toastText: String = "已复制") {
        val ctx = appContext ?: return
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("caih", text))
            toast(toastText)
        } catch (_: Throwable) {
            toast("复制失败，请手动选择")
        }
    }

    fun openInBrowser(url: String) {
        val ctx = appContext ?: return
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Throwable) {
            toast("没有可打开链接的应用")
        }
    }

    /**
     * 打开系统的“电池优化”列表，让用户把本应用加入白名单。
     * 国产 ROM（小米/华为/OPPO/vivo…）即使有前台服务也会在后台被清理，
     * 这里只能把用户送到系统设置页，无法代替用户操作。
     */
    fun openBatteryOptimizationSettings() {
        val ctx = appContext ?: return
        try {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            toast("请把本应用加入“不优化/允许后台运行”名单")
        } catch (_: Throwable) {
            try {
                ctx.startActivity(
                    Intent(android.provider.Settings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (_: Throwable) {
                toast("无法打开系统设置")
            }
        }
    }

    // ------------------------------------------------------------------ 一起听

    fun createRoom(userIdInput: String) {
        ListenTogether.setLocalUserId(userIdInput)
        ListenTogether.connectAndJoin(room = null, id = userIdInput)
    }

    /** A pasted invitation must belong to the selected service, just like an incoming app link. */
    fun invitationCode(input: String): String? {
        val raw = input.trim()
        val value = if (raw.contains("://")) {
            runCatching { parseDeepLink(Uri.parse(raw))?.room }.getOrNull() ?: return null
        } else raw
        return value.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }?.uppercase()
    }

    fun joinRoom(roomCode: String, userIdInput: String) {
        if (roomCode.isBlank()) {
            toast("请输入房间码")
            return
        }
        ListenTogether.setLocalUserId(userIdInput)
        ListenTogether.connectAndJoin(room = roomCode.trim().uppercase(), id = userIdInput)
    }

    fun leaveRoom() {
        cancelRemoteFollow()
        ListenTogether.leave()
        toast("已离开房间")
    }

    private fun applyRate(rate: Float?) {
        if (rate != null && rate in 0.5f..2f) PlayerController.updateRate(rate)
    }

    private fun handleRoom(room: String?) {
        if (room.isNullOrBlank()) return
        pendingRoomCode = room.uppercase()
        listenSheetOpen = true
        toast("邀请房间码 ${room.uppercase()}，点击「加入」即可")
    }

    /**
     * 停止跟随远端（用户自己动手了 / 离开房间）。
     *
     * 不做这一步的话，几百毫秒后那条“跟随重试”会把用户刚选好的歌又拉回对端那首，
     * 看起来就是“我点了别的歌，它自己跳回去”。
     */
    fun cancelRemoteFollow() {
        cancelRoomPlaylistLoad()
        followGeneration++
        followAttempts = 0
        followPending = false
        latestRemote = null
        PlayerController.correctDrift(1f)
        refreshedSong = null
        lastSeekAt = -10000L
    }

    private fun cancelRoomPlaylistLoad() {
        if (remoteApplyInFlight) {
            playlistRequestId++
            loadingPlaylistId = null
            remoteApplyInFlight = false
        }
    }

    /**
     * 应用一条远端播放状态。
     *
     * 保留网页 applyRemoteState 的语义：先切歌单、先对齐倍速、按消息延迟补偿进度、期间抑制回声广播。
     *
     * 这次修的重点（网页 ↔ APP 互通时“网页开始播、APP 却暂停”）：
     *   1. **不再盲从 playing=false**。网页端只在用户操作后 250ms / 切歌后 600ms 采样一次状态，
     *      而 Howler 在音频 load 完之前 `play()` 只是排队、`playing()` 还是 false、`seek()` 还是 0，
     *      网页又**没有**在真正开始播放时补发 —— 于是它发出来的是
     *      `{index, time:0, playing:false}`：APP 原来照单全收，`autoplay=false` 加载 → 一直暂停。
     *      现在这种“一点播放进度都没有”的 false 按“对端正在加载这首”处理（见 [RemoteSyncPolicy]）。
     *   2. **迟到的旧状态不许覆盖新意图**（按服务端 ts 单调过滤）。
     *   3. **跟随要收敛**：远端要求播放时一次 resume/play 不够（缓冲、焦点被抢、刚报错都会停在暂停），
     *      按**最新**意图重试若干次；不再像以前那样拿旧快照反复应用 —— 旧快照里的 playing=false
     *      恰恰会在歌加载完成的那一秒把播放按停。
     *   4. 原来的几处**静默失败**（本地歌单为空且拿不到歌单就丢、越界序号 play() 直接 return）
     *      改成有日志、有提示。
     */
    fun applyRemoteState(state: RemoteState) {
        if (state.revision == 0L && state.ts < lastRemoteTs) {
            Diag.log("LT", "忽略迟到的旧状态（ts=${state.ts} < $lastRemoteTs）")
            return
        }
        lastRemoteTs = state.ts
        if (state.playlistId != null && state.playlistId != loadingPlaylistId) cancelRoomPlaylistLoad()
        if (!state.pulse) refreshedSong = null
        latestRemote = state
        followAttempts = 0
        ListenTogether.suppressSync(1500)
        applyLatestRemote()
    }

    /**
     * 用“最新远端意图 + 本地此刻的状态”决定怎么做。
     *
     * 收敛重试也走这里（所以永远用 [latestRemote] 重算，而不是重放旧快照）。
     *
     * @param forceRestart 刚换完歌单时为 true：此时 setPlaylist 只重置了序号，
     *   必须真的去拉流，不能进“同一首歌等它准备好”的分支（那条分支下永远等不到）。
     */
    private fun applyLatestRemote(forceRestart: Boolean = false) {
        val state = latestRemote ?: return

        // 本地歌单还没加载出来：先把对端歌单拉起来再应用（原来是直接丢掉这条状态，界面看起来毫无反应）
        if (PlayerController.songs.isEmpty()) {
            val target = state.playlistId ?: selectedPlaylistId
            if (target == null) {
                Diag.log("LT", "本地歌单为空且对端没带歌单 id，稍后重试")
                scheduleConverge()
                return
            }
            if (remoteApplyInFlight) return
            Diag.log("LT", "本地歌单为空，先加载 $target 再应用远端状态")
            loadPlaylist(
                target,
                fromRoom = true,
                onLoaded = {
                    if (PlayerController.songs.isEmpty()) hintIndexOutOfRange(state, 0)
                    else applyLatestRemote(forceRestart = true)
                },
                onFailed = {
                    scheduleConverge()
                },
            )
            return
        }

        val local = RemoteSyncPolicy.Local(
            index = PlayerController.currentIndex,
            isPlaying = PlayerController.isPlaying,
            positionSec = PlayerController.positionSec,
        )
        val decision = RemoteSyncPolicy.decide(state, local)
        Diag.log(
            "LT",
            "远端状态 ${describeRemote(state)} → ${decision.name}：" +
                RemoteSyncPolicy.explain(state, local, decision),
        )
        if (decision == RemoteSyncPolicy.Decision.IGNORE_LOAD_ECHO ||
            decision == RemoteSyncPolicy.Decision.IGNORE_OTHER_SONG_PAUSE
        ) {
            return
        }

        val playing = decision == RemoteSyncPolicy.Decision.PLAY
        val rate = if (state.rate > 0f) state.rate else 1f
        val targetTime = remoteTargetTime(state)

        if (Math.abs(PlayerController.rate - rate) > 0.01f) {
            PlayerController.updateRate(rate)
        }

        val statePlaylist = state.playlistId
        if (statePlaylist != null && statePlaylist != selectedPlaylistId) {
            if (remoteApplyInFlight && loadingPlaylistId == statePlaylist) return
            Diag.log("LT", "远端歌单与本地不同，先切到 $statePlaylist")
            loadPlaylist(
                statePlaylist,
                fromRoom = true,
                onLoaded = { applyLatestRemote(forceRestart = true) },
                onFailed = { scheduleConverge() },
            )
            return
        }

        val songs = PlayerController.songs
        // The server directory may have changed since either listener opened the playlist.
        val index = if (state.song.isBlank()) state.index else songs.indexOfFirst { it.fileName == state.song }
        if (index !in songs.indices && statePlaylist != null && refreshedSong != state.song) {
            refreshedSong = state.song
            loadPlaylist(statePlaylist, fromRoom = true, onFailed = { scheduleConverge() },
                onLoaded = { applyLatestRemote() })
            return
        }
        if (index !in songs.indices) {
            Diag.log("LT", "远端第 ${state.index} 首超出本地歌单（${songs.size} 首），无法播放")
            hintIndexOutOfRange(state, songs.size)
            return
        }

        val sameSong = !forceRestart &&
            index == PlayerController.currentIndex &&
            PlayerController.hasPlayer
        if (!sameSong) {
            Diag.log("LT", "跟随远端切歌 #${state.index} @${LrcParser.formatTime(targetTime)} playing=$playing")
            playRemoteSong(index, targetTime, autoplay = playing)
            if (playing) scheduleConverge()
            return
        }

        if (!PlayerController.isPrepared) {
            // 同一首歌还在 prepare/缓冲：等它就绪再对齐，别把流重启一遍
            if (playing) {
                // 之前可能被“对端在加载途中按了暂停”取消过自动播放，现在对端又要播了 → 重新置位，
                // 否则歌加载完仍然停着（看起来就是“一直暂停”）
                PlayerController.allowPendingAutoplay("远端要求播放")
            } else {
                // 对端在歌还没加载完时又按了暂停：把已经排队的自动播放撤掉，
                // 否则歌一加载完就自己响起来，对端那次暂停等于没按。
                PlayerController.cancelPendingAutoplay("远端已暂停")
            }
            Diag.log("LT", "同一首 #${state.index} 还在加载，等它就绪再对齐")
            scheduleConverge()
            return
        }

        // Clock samples must never resume a local pause (e.g. transient loss of audio focus).
        if (state.pulse && !PlayerController.playIntent && !PlayerController.isPlaying) return
        val now = android.os.SystemClock.elapsedRealtime()
        val alignment = RemoteSyncPolicy.alignment(state, targetTime, PlayerController.positionSec,
            PlayerController.isPlaying, PlayerController.isBuffering, now - lastSeekAt, ListenTogether.latency)
        PlayerController.correctDrift(alignment.speedFactor)
        if (alignment.seek) {
            lastSeekAt = now
            val duration = PlayerController.durationSec
            val value = if (duration > 0) targetTime.coerceAtMost((duration - 0.15).coerceAtLeast(0.0)) else targetTime
            PlayerController.seekTo(value)
        }
        if (playing) {
            if (!PlayerController.isPlaying) PlayerController.resume(PlayerController.REASON_REMOTE)
            if (!PlayerController.isPlaying) scheduleConverge() // 焦点被抢/启动失败 → 稍后再补
        } else if (PlayerController.isPlaying) {
            PlayerController.pause(PlayerController.REASON_REMOTE)
        }
    }

    /**
     * 跟随收敛：远端要求播放时，隔一段时间按最新意图再对一次，直到真的放起来。
     *
     * 停手条件（关键，避免“用户按了暂停它过一会儿又自己放起来”）：
     *   · 用户动手了 / 离开房间 → [cancelRemoteFollow]；
     *   · 同一首歌已经就绪却没有任何人要求播放（用户、通知栏、耳机、音频焦点被来电抢走
     *     都会把 playIntent 收回）→ [followAllowed] 返回 false；
     *   · 次数用尽 → 交给播放器自己的 prepare 看门狗 / 错误重试。
     */
    private fun scheduleConverge() {
        if (followPending) return
        if (!followAllowed()) return
        if (followAttempts >= MAX_FOLLOW_ATTEMPTS) {
            convergeFinalAttempt()
            return
        }
        followAttempts++
        followPending = true
        val generation = followGeneration
        MainThread.postDelayed(CONVERGE_DELAY_MS) {
            if (generation != followGeneration) return@postDelayed // 用户动手了：作废
            followPending = false
            if (!followAllowed()) return@postDelayed // 已经被暂停：停手
            Diag.log(
                "LT",
                "跟随收敛第 $followAttempts 次（playing=${PlayerController.isPlaying} " +
                    "prepared=${PlayerController.isPrepared} intent=${PlayerController.playIntent}）",
            )
            applyLatestRemote()
        }
    }

    /** 还要继续替远端“把播放落实到位”吗 */
    private fun followAllowed(): Boolean {
        val state = latestRemote ?: return false
        if (PlayerController.isPrepared &&
            PlayerController.currentIndex == state.index &&
            !PlayerController.playIntent
        ) {
            return false // 同一首歌已就绪却没人要求播放 → 被谁暂停了，别再自作主张
        }
        return true
    }

    /**
     * 远端目标进度。
     *
     * 延迟补偿只在**对端明确说自己正在播放**时生效（与网页 applyRemoteState 一致）：
     * 那条“还在加载”的样本（playing=false）本来就没有进度可言，再按 lag 往前推
     * 会让 APP 从一个莫名其妙的位置开始（房间里的状态可能是几分钟前的）。
     */
    private fun remoteTargetTime(state: RemoteState): Double = ListenTogether.targetTime(state)

    /**
     * 收敛次数用尽：到此为止，交给播放器自己的 prepare 看门狗 / 错误重试。
     *
     * 这里**故意不再“重新拉流”**：上一版在这里重拉过一次，而重拉会把位置清回 0，
     * 只要对端也在跟随，就会互相把对方拉回开头（“一直跳回最开始播放，再暂停”）。
     * 远端要播放这件事已经用 resume 重试了 [MAX_FOLLOW_ATTEMPTS] 次，足够了；
     * 真的放不出来时播放器自己有 25s prepare 看门狗、错误重试和提示。
     */
    private fun convergeFinalAttempt() {
        Diag.log(
            "LT",
            "跟随收敛结束（prepared=${PlayerController.isPrepared} " +
                "playing=${PlayerController.isPlaying} intent=${PlayerController.playIntent}）",
        )
    }

    private fun hintIndexOutOfRange(state: RemoteState, localCount: Int) {
        val key = "${state.playlistId}#${state.index}/$localCount"
        if (key == lastRangeHintKey) return
        lastRangeHintKey = key
        toast("一起听：对端第 ${state.index + 1} 首不在本地歌单里（本地 $localCount 首），可能歌单不一致")
    }

    private fun describeRemote(state: RemoteState): String =
        "${state.playlistId ?: "-"} #${state.index} @${LrcParser.formatTime(state.time)} " +
            "${if (state.playing) "播放" else "暂停"} ${"%.2f".format(state.rate)}x"

    // ------------------------------------------------------------------ 深链

    /** 处理 ?p=歌单&s=歌名&t=秒&r=倍速&room=房间码（网页里的 URL 参数处理） */
    fun handleDeepLink(link: DeepLink) {
        if (playlists.isEmpty() && scanning) {
            pendingDeepLink = link
            return
        }
        openSharedSong(link)
        handleRoom(link.room)
    }

    private fun openSharedSong(link: DeepLink) {
        val playlistId = link.playlistId ?: return
        cancelRemoteFollow()
        loadPlaylist(playlistId, onLoaded = {
            applyRate(link.rate)
            val idx = findSongIndex(link.song)
            if (idx >= 0) playSongAt(idx, link.timeSec, autoplay = true)
            else if (!link.song.isNullOrBlank()) toast("歌单里找不到分享的歌曲")
        })
    }

    fun parseDeepLink(uri: Uri?): DeepLink? {
        if (uri == null || !uri.isHierarchical || serverAddress.isBlank()) return null
        val base = uri.buildUpon().clearQuery().fragment(null).build().toString()
        if (ServerAddress.parse(base) != serverAddress) return null
        val p = uri.getQueryParameter("p")
        val s = uri.getQueryParameter("s")
        val t = uri.getQueryParameter("t")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: 0.0
        val r = uri.getQueryParameter("r")?.toFloatOrNull()?.takeIf { it.isFinite() }
        val room = uri.getQueryParameter("room")
        if (p == null && s == null && t <= 0.0 && r == null && room == null) return null
        return DeepLink(playlistId = p, song = s, timeSec = t, rate = r, room = room)
    }

    fun toast(message: String) {
        val ctx = appContext ?: return
        MainThread.post {
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
        }
    }

    /** 搜索：只在当前歌单内过滤（网页的 inline search + 选歌弹窗搜索） */
    fun filteredSongs(query: String): List<Song> {
        val songs = PlayerController.songs
        if (query.isBlank()) return songs
        val q = query.trim().lowercase()
        return songs.filter { it.name.lowercase().contains(q) }
    }
}
