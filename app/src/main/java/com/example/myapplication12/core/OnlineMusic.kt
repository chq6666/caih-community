package com.example.myapplication12.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.myapplication12.net.CloudMusicApi
import com.example.myapplication12.net.CloudMusicApi.Track
import com.example.myapplication12.net.ServerApi
import java.util.UUID

object OnlineMusic {
    var userId by mutableStateOf("")
        private set
    var sources by mutableStateOf<List<CloudMusicApi.Source>>(emptyList())
        private set
    private var catalogVersion = 0
    var jobSource by mutableStateOf("")
        private set
    var source by mutableStateOf<CloudMusicApi.Source?>(null)
        private set
    var sourceError by mutableStateOf<String?>(null)
        private set
    var sourceLoading by mutableStateOf(false)
        private set
    var keyword by mutableStateOf("")
    var searching by mutableStateOf(false)
        private set
    var searchResults by mutableStateOf<List<Track>>(emptyList())
        private set
    var searchError by mutableStateOf<String?>(null)
        private set
    var importText by mutableStateOf("")
    var importing by mutableStateOf(false)
        private set
    var importName by mutableStateOf("")
        private set
    var importTracks by mutableStateOf<List<Track>>(emptyList())
        private set
    var importError by mutableStateOf<String?>(null)
        private set
    var quality by mutableStateOf("320k")
    var nameTemplate by mutableStateOf(0)
    var targetPlaylistId by mutableStateOf<String?>(null)
    var selectedTrack by mutableStateOf<Track?>(null)
    var singleName by mutableStateOf("")
    var newPlaylistName by mutableStateOf("")
    var newPlaylistPublic by mutableStateOf(true)
    var playlistOpMessage by mutableStateOf("")
    var batchRunning by mutableStateOf(false)
        private set
    var batchDone by mutableStateOf(0)
        private set
    var batchTotal by mutableStateOf(0)
        private set
    var batchCurrent by mutableStateOf("")
        private set
    var batchSummary by mutableStateOf("")
        private set
    var batchLog by mutableStateOf<List<String>>(emptyList())
        private set
    private var activeId: String? = null
    private var pollErrors = 0

    // Keep unfinished job receipts scoped to their server. The old job continues
    // on that host and is picked up again when the user switches back.
    fun init() {
        activeId = null
        catalogVersion++
        sources = emptyList()
        jobSource = ""
        source = null
        sourceError = null
        sourceLoading = false
        userId = ""
        keyword = ""
        searching = false
        searchResults = emptyList()
        searchError = null
        importText = ""
        importing = false
        clearImport()
        quality = "320k"
        targetPlaylistId = null
        selectedTrack = null
        singleName = ""
        newPlaylistName = ""
        newPlaylistPublic = true
        playlistOpMessage = ""
        batchRunning = false
        batchDone = 0
        batchTotal = 0
        batchCurrent = ""
        batchSummary = ""
        batchLog = emptyList()
        pollErrors = 0
        if (Config.BASE_URL.isBlank()) return
        val prefs = AppController.prefs
        userId = prefs.listenUserId.orEmpty().ifBlank { "用户" + (1000..9999).random() }
        prefs.listenUserId = userId
        prefs.cloudJob?.let { id ->
            activeId = id
            batchRunning = true
            batchCurrent = "正在恢复云端进度…"
            poll(id)
        }
    }

    fun renameUser(newName: String) {
        val clean = newName.trim().take(20)
        if (clean.isEmpty() || clean == userId || batchRunning) return
        userId = clean
        AppController.prefs.listenUserId = clean
        targetPlaylistId = null
        AppController.libraryUserChanged()
    }

    fun loadSource() {
        if (sourceLoading) return
        sourceLoading = true
        sourceError = null
        Worker.run {
            val result = runCatching { CloudMusicApi.sources() }
            MainThread.post {
                sourceLoading = false
                sourceError = result.exceptionOrNull()?.message
                val list = result.getOrNull() ?: return@post
                sources = list.sources
                val preferred = AppController.prefs.sourceId
                chooseSource(sources.firstOrNull { it.id == preferred }
                    ?: sources.firstOrNull { it.id == list.defaultId } ?: sources.first())
            }
        }
    }

    fun chooseSource(choice: CloudMusicApi.Source) {
        if (choice !in sources) return
        if (choice.catalog != source?.catalog) {
            catalogVersion++
            searching = false
            searchResults = emptyList()
            searchError = null
            selectedTrack = null
            singleName = ""
            importing = false
            clearImport()
        }
        source = choice
        AppController.prefs.sourceId = choice.id
        if (quality !in choice.qualities) {
            quality = choice.qualities.firstOrNull { it == "320k" } ?: choice.qualities.first()
        }
    }

    fun search() {
        val id = source?.id ?: return
        val version = catalogVersion
        val query = keyword.trim()
        if (query.isEmpty() || searching) return
        selectedTrack = null
        searchResults = emptyList()
        searching = true
        searchError = null
        Worker.run {
            val result = runCatching { CloudMusicApi.search(query, id) }
            MainThread.post {
                if (version != catalogVersion) return@post
                searching = false
                searchResults = result.getOrDefault(emptyList())
                if (searchResults.isEmpty()) searchError = result.exceptionOrNull()?.message ?: "没有找到相关歌曲"
            }
        }
    }

    fun parseImport() {
        val chosen = source?.takeIf { it.playlists } ?: return
        val version = catalogVersion
        val text = importText.trim()
        if (text.isEmpty() || importing) return
        clearImport()
        importing = true
        Worker.run {
            val result = runCatching { CloudMusicApi.playlist(text, chosen.id) }
            MainThread.post {
                if (version != catalogVersion) return@post
                importing = false
                importName = result.getOrNull()?.first.orEmpty()
                importTracks = result.getOrNull()?.second.orEmpty()
                if (importTracks.isEmpty()) importError = result.exceptionOrNull()?.message ?: "歌单为空"
            }
        }
    }

    fun clearImport() {
        importName = ""
        importTracks = emptyList()
        importError = null
    }

    fun labelFor(track: Track): String = when (nameTemplate) {
        1 -> track.name
        2 -> if (track.artists.isBlank()) track.name else "${track.artists} - ${track.name}"
        else -> track.defaultLabel
    }

    fun target(): Playlist? {
        val options = uploadablePlaylists()
        return if (targetPlaylistId != null) options.firstOrNull { it.id == targetPlaylistId }
            else options.firstOrNull { it.id == AppController.selectedPlaylistId }
                ?: options.firstOrNull { !it.isUserPlaylist }
    }

    fun startSingle() {
        val track = selectedTrack ?: return
        submit(listOf(track.id to ServerApi.sanitizeSongName(singleName.ifBlank { track.defaultLabel })))
    }

    fun startBatch() = submit(importTracks.map { it.id to ServerApi.sanitizeSongName(labelFor(it)) })

    private fun submit(items: List<Pair<Long, String>>) {
        if (batchRunning || items.isEmpty()) return
        val target = target() ?: return AppController.toast("请先选择目标歌单")
        val chosen = source ?: return AppController.toast("云端音源尚未就绪")
        jobSource = chosen.name
        val id = UUID.randomUUID().toString()
        val user = userId
        val q = quality
        batchRunning = true
        batchDone = 0
        batchTotal = items.size
        batchCurrent = "正在提交至「${target.name}」"
        batchSummary = ""
        batchLog = emptyList()
        pollErrors = 0
        activeId = id
        AppController.prefs.cloudJob = id
        Worker.run {
            val result = runCatching { CloudMusicApi.submit(id, user, target.id, q, items, chosen.id) }
            MainThread.post { receive(id, result) }
        }
    }

    fun cancel() {
        val id = activeId ?: return
        Worker.run {
            runCatching { CloudMusicApi.cancel(id) }.onFailure {
                MainThread.post { if (activeId == id) AppController.toast("取消未确认，请稍后再试") }
            }
        }
    }

    private fun poll(id: String) {
        if (activeId != id) return
        val after = batchLog.size
        Worker.run {
            val result = runCatching { CloudMusicApi.status(id, after) }
            MainThread.post { receive(id, result) }
        }
    }

    private fun receive(id: String, result: Result<CloudMusicApi.Job>) {
        if (id != activeId) return
        val job = result.getOrNull()
        if (job == null) {
            val error = result.exceptionOrNull()
            if (error is CloudMusicApi.Rejected) {
                finish(error.message ?: "添加失败")
            } else {
                // A lost POST response is ambiguous. Query the original receipt instead of adding twice.
                batchCurrent = "网络不稳，正在向云端确认进度…"
                val delay = 1000L shl (++pollErrors).coerceAtMost(4)
                MainThread.postDelayed(delay) { poll(id) }
            }
            return
        }
        pollErrors = 0
        if (job.sourceName.isNotBlank()) jobSource = job.sourceName
        batchDone = job.done
        batchTotal = job.total
        batchLog = batchLog + job.log
        batchCurrent = job.current.ifEmpty { "云端排队中" }
        if (batchLog.size < batchDone) {
            MainThread.postDelayed(50) { poll(id) }
        } else if (job.state == "done" || job.state == "cancelled") {
            val prefix = if (job.state == "done") "完成" else "已取消"
            finish("$prefix · 新增 ${job.added} · 跳过 ${job.skipped} · 失败 ${job.failed}")
            if (job.target == AppController.selectedPlaylistId) AppController.refreshCurrentPlaylist(job.target)
            AppController.refreshPlaylistsMeta()
        } else {
            MainThread.postDelayed(if (AppController.onlineSheetOpen) 1300 else 7000) { poll(id) }
        }
    }

    private fun finish(message: String) {
        batchSummary = message
        batchRunning = false
        batchCurrent = ""
        activeId = null
        AppController.prefs.cloudJob = null
        if (!AppController.onlineSheetOpen) AppController.toast(message)
    }

    // ---------------------------------------------------------------- 歌单管理

    fun createPlaylist() {
        val name = newPlaylistName.trim()
        if (name.isEmpty()) {
            playlistOpMessage = "请输入歌单名"
            return
        }
        Worker.run {
            val (id, msg) = ServerApi.createPlaylist(userId, name, newPlaylistPublic)
            MainThread.post {
                playlistOpMessage = if (id != null) "已创建「$name」（${if (newPlaylistPublic) "公开" else "私有"}）" else msg
                if (id != null) {
                    newPlaylistName = ""
                    targetPlaylistId = id
                    AppController.rescan()
                }
            }
        }
    }

    fun deletePlaylist(id: String) {
        Worker.run {
            val err = ServerApi.deletePlaylist(userId, id)
            MainThread.post {
                playlistOpMessage = if (err == null) "已删除歌单（含歌曲文件）" else err
                if (err == null && targetPlaylistId == id) targetPlaylistId = null
                if (err == null) {
                    if (AppController.selectedPlaylistId == id) AppController.selectPlaylist(
                        AppController.playlists.firstOrNull { it.id != id }?.id ?: "music"
                    )
                    AppController.rescan()
                }
            }
        }
    }

    /** 我的（可管理的）歌单 */
    fun myPlaylists(): List<Playlist> =
        AppController.playlists.filter { it.isUserPlaylist && it.owner == userId }

    /** 可作为上传目标的歌单：服务器默认公开歌单 + 自己的公开/私有歌单 */
    fun uploadablePlaylists(): List<Playlist> =
        AppController.playlists.filter { !it.isUserPlaylist || it.owner == userId }
}
