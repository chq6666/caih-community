package com.example.myapplication12.core

import java.net.URLDecoder

/** 一首歌，对应网页里 `<li data-src="/music/xxx.mp3">歌名</li>` */
data class Song(
    val index: Int,
    /** 列表里显示的名字（li 的文本，服务端已经解码过） */
    val name: String,
    /** 服务端给出的原始相对路径，形如 `/music/24%2C7%2C%20365%20-%20Elijah%20Woods.mp3` */
    val src: String,
    /** 追加到播放地址后的查询串（私有歌单需要 ?u=<主人> 才能访问文件） */
    val urlQuery: String = "",
    val compactTags: Boolean = false,
) {
    /** 播放地址（明文 HTTP） */
    val url: String get() = Config.BASE_URL + src + urlQuery

    val tagUrl: String get() = if (compactTags) Config.BASE_URL + "/tags" + src + urlQuery else url

    fun streamUrl(mode: String, session: String): String {
        if (!compactTags || mode == "original") return url
        val separator = if (urlQuery.isEmpty()) "?" else "&"
        return "$url${separator}stream=$mode&sid=$session"
    }

    /** 文件名（URL 编码状态，`xxx.mp3`） */
    val encodedFileName: String get() = src.substringAfterLast('/')

    /** 文件名（已解码，`xxx.mp3`） */
    val fileName: String
        get() = runCatching { URLDecoder.decode(encodedFileName, "UTF-8") }.getOrDefault(encodedFileName)

    /** 去掉扩展名的歌名，歌词接口 /lyrics/:playlistId/:song 需要它 */
    val baseName: String
        get() {
            val f = fileName
            val dot = f.lastIndexOf('.')
            return if (dot > 0) f.substring(0, dot) else f
        }

    val extension: String
        get() {
            val f = fileName
            val dot = f.lastIndexOf('.')
            return if (dot >= 0) f.substring(dot + 1).lowercase() else ""
        }
}

/** 一个歌单（服务端的一个目录） */
data class Playlist(
    val id: String,
    val songs: List<Song>,
    /** 默认名字 = 文件夹名 */
    val name: String = Config.defaultPlaylistName(id),
    /** server = 服务器默认歌单（music*）；user = 用户歌单（yh*） */
    val kind: String = "server",
    /** 用户歌单的主人（server 歌单为 null） */
    val owner: String? = null,
    /** 用户歌单是否公开（服务器默认歌单恒为 true） */
    val isPublic: Boolean = true,
    /** 服务器索引里报告的歌曲数（还没加载歌曲列表时展示用） */
    val songCount: Int = -1,
    /** 访问歌单内文件需要的查询串（私有歌单 = "?u=<主人>"） */
    val urlQuery: String = "",
) {
    val isUserPlaylist: Boolean get() = kind == "user"
    val displayCount: Int get() = if (songs.isEmpty() && songCount >= 0) songCount else songs.size
    val isMine: Boolean get() = kind == "user" && owner != null
}

/** 歌单探测结果，附带停止原因便于在界面上解释 */
data class DiscoveryResult(
    val playlists: List<Playlist>,
    val probed: List<String>,
    val stopReason: StopReason,
)

enum class StopReason {
    /** 请求失败（服务端 4xx/5xx 或网络错误）—— 用户要求的“第一次请求失败就停” */
    REQUEST_FAILED,

    /** 请求成功但歌单为空：线上服务端对不存在的目录也返回 200 空列表，用空列表兜底 */
    EMPTY_PLAYLIST,

    /** 达到探测上限 */
    LIMIT_REACHED,
}

/** 一行歌词：en 为主歌词，zh 为翻译（可能为空） */
data class LyricsLine(
    val timeSec: Double,
    val en: String,
    val zh: String,
)

/** 音频内嵌元数据（封面 + 歌词） */
class AudioTags(
    val cover: ByteArray?,
    val lyrics: String?,
)

/** 一起听：房间成员 */
data class LtUser(val id: String, val isHost: Boolean)

/** 一起听：同步状态，对应 server.js 里的 `state` 字段 */
data class RemoteState(
    val playlistId: String?,
    val index: Int,
    val time: Double,
    val playing: Boolean,
    val rate: Float,
    val ts: Long,
    val explicit: Boolean = false,
    val pulse: Boolean = false,
    val revision: Long = 0L,
    val song: String = "",
    val loading: Boolean = false,
)

data class ChatMessage(
    val id: Long, val clientId: String, val user: String, val text: String, val sentAt: Long,
    val failed: Boolean = false,
)
