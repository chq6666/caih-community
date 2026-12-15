package com.example.myapplication12.core

import com.example.myapplication12.BuildConfig

object Config {
    val defaultServer: String = BuildConfig.DEFAULT_SERVER

    // Workers keep the address they started with. A stale result must never
    // replace the current library, even when switching A → B → A.
    class Session(val base: String)
    @Volatile private var current = Session(defaultServer)
    private val workerSession = ThreadLocal<Session>()

    internal val session: Session get() = workerSession.get() ?: current
    val BASE_URL: String get() = session.base
    val WS_URL: String get() = ServerAddress.socket(BASE_URL)

    internal fun select(base: String) {
        require(base.isEmpty() && defaultServer.isEmpty() || base == ServerAddress.parse(base))
        current = Session(base)
    }

    internal fun runFor(snapshot: Session, task: () -> Unit) {
        if (snapshot !== current) return
        workerSession.set(snapshot)
        try { task() } finally { workerSession.remove() }
    }

    /** 歌单目录探测起点：music, music1, music2 ... */
    const val PLAYLIST_PREFIX = "music"

    /** 探测上限，避免服务端对不存在的目录也返回 200 时无限循环 */
    const val PLAYLIST_SCAN_LIMIT = 64

    /** 首页视频，对应网页里的 `<video src="./video/sp0.mp4">` */
    const val VIDEO_PATH = "/video/sp0.mp4"

    /** 读取音频元数据时只取前 1 MB（网页里 `Range: bytes=0-1048575`） */
    const val METADATA_RANGE_BYTES = 1024 * 1024

    /**
     * 是否在“音频里没有内嵌歌词”时再请求 server.js 的 `/lyrics/:playlistId/:song`。
     *
     * 默认关闭：网页端只用内嵌标签，服务端那份 `.lrc` 是独立的文件，可能和音频不是同一版本，
     * 一旦用上就会“歌词和歌声对不上”。需要时把它改成 true 即可。
     */
    const val LYRICS_ENDPOINT_FALLBACK = false

    /** 网页默认曲目显示名（歌单下拉的文案），APP 里用文件夹名作为默认名字 */
    fun defaultPlaylistName(id: String) = id
}
