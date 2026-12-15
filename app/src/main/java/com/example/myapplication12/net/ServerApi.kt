package com.example.myapplication12.net

import com.example.myapplication12.core.Config
import com.example.myapplication12.core.Playlist
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 服务器歌单体系接口（server.js 新增的路由）：
 *
 *   GET  /playlists       全歌单索引（music* 服务器歌单 + yh* 用户歌单，带归属/公开私有元数据）
 *   POST /create-playlist 用户创建歌单（yh<用户>_<歌单名>，公开或私有）
 *   POST /delete-playlist 删除自己的歌单（连歌曲文件一起）
 *
 * 权限模型（服务器裁决）：向服务器默认公开歌单提交人人可以；
 * 别人建立的用户歌单既不能传也不能删；私有歌单只有主人可见可访问。
 */
object ServerApi {

    class IndexEntry(
        val id: String,
        val kind: String,          // "server" | "user"
        val name: String,
        val owner: String,
        val isPublic: Boolean,
        val songCount: Int,
    )


    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** This probe has no side effects and sends no user, song or job data. */
    fun probe(base: String): String {
        val response = Http.request("$base/playlists", timeoutMs = 5000)
            ?: return "连接失败。请检查地址、网络和服务器证书，或保存后再试。"
        if (response.isOk) {
            val data = runCatching { JSONObject(response.text) }.getOrNull()
            val count = data?.optJSONArray("playlists")?.length()
            if (data?.optInt("code", 1) == 0 && count != null) {
                val summary = "连接成功 · 已找到 ${count} 个歌单"
                // Older servers have no health endpoint. A missing status must not block switching.
                val details = runCatching {
                    val health = Http.request("$base/health", timeoutMs = 2000)?.takeIf { it.isOk }
                        ?.let { JSONObject(it.text) } ?: return@runCatching null
                    if (health.optString("service") != "caih" || health.optInt("version") < 2) return@runCatching null
                    val compression = health.optJSONObject("compression")
                    val quality = when {
                        compression?.optString("mode") == "off" -> "压缩已关闭"
                        health.optJSONObject("encoder")?.optBoolean("aac") != true -> "未启用音频转码"
                        compression?.optBoolean("accepting") == false -> "负载较高，暂缓新转码"
                        compression?.optString("mode") == "auto" -> "自动压缩已开启"
                        else -> "音频压缩已开启"
                    }
                    val rate = health.optJSONObject("audio")?.optInt("budgetKbps") ?: 0
                    val budget = when {
                        rate <= 0 -> ""
                        rate % 1000 == 0 -> " · 共享上限 ${rate / 1000} Mbps"
                        else -> " · 共享上限 $rate kbps"
                    }
                    quality + budget
                }.getOrNull()
                return if (details == null) summary else "$summary\n$details"
            }
        }
        if (response.code == 404 || response.isOk) {
            val legacy = Http.request("$base/music-list/music", timeoutMs = 5000)
            if (legacy?.isOk == true && (legacy.text.isBlank() || PlaylistApi.parseSongs(legacy.text).isNotEmpty())) {
                return "已连接旧版服务 · 部分云端功能可能不可用"
            }
        }
        return "未识别到音乐服务（HTTP ${response.code}），请检查地址和端口。"
    }

    /** 拉取服务器全歌单索引；服务器没部署新接口（404）或失败时返回 null，调用方回退到纯探测 */
    fun fetchPlaylistsIndex(timeoutMs: Int = 12000): List<IndexEntry>? {
        val body = Http.getText("${Config.BASE_URL}/playlists", timeoutMs) ?: return null
        return try {
            val json = JSONObject(body)
            if (json.optInt("code", 1) != 0) return null
            val arr = json.optJSONArray("playlists") ?: return null
            val list = ArrayList<IndexEntry>(arr.length())
            val ids = hashSetOf<String>()
            for (i in 0 until arr.length()) {
                // Treat a malformed index like a failed request, never a command to empty the local library.
                val o = arr.optJSONObject(i) ?: return null
                if (o.optString("id").isBlank() || !ids.add(o.optString("id")) ||
                    o.optString("kind") !in setOf("server", "user")) return null
                list += IndexEntry(
                    id = o.optString("id"),
                    kind = o.optString("kind", "server"),
                    name = o.optString("name", o.optString("id")),
                    owner = o.optString("owner"),
                    isPublic = o.optBoolean("isPublic", true),
                    songCount = o.optInt("songCount", 0),
                )
            }
            list
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 把索引转成 APP 歌单列表：music* 保持原探测结果（含歌曲），yh* 直接建元数据条目。
     * 私有歌单只保留自己的，并带上 ?u= 查询串（列表接口和音频文件都要）。
     */
    fun mergePlaylists(probed: List<Playlist>, index: List<IndexEntry>?, myUserId: String): List<Playlist> {
        if (index == null) return probed
        val result = ArrayList<Playlist>(probed.size + index.size)
        index.filter { it.kind == "server" }.forEach { e ->
            result += Playlist(e.id, emptyList(), e.name, songCount = e.songCount)
        }
        index.filter { it.kind == "user" }.forEach { e ->
            if (e.isPublic || e.owner == myUserId) {
                result += Playlist(
                    id = e.id,
                    songs = emptyList(),
                    name = e.name,
                    kind = "user",
                    owner = e.owner,
                    isPublic = e.isPublic,
                    songCount = e.songCount,
                    urlQuery = if (e.isPublic) "" else "?u=${enc(myUserId)}",
                )
            }
        }
        return result
    }

    /** 用户创建歌单（pub=0 私有 / 1 公开）；返回歌单 id 或 null（message 带失败原因） */
    fun createPlaylist(user: String, name: String, public: Boolean): Pair<String?, String> {
        val url = "${Config.BASE_URL}/create-playlist?user=${enc(user)}&name=${enc(name)}&pub=${if (public) "1" else "0"}"
        val body = Http.postBytes(url, ByteArray(0), timeoutMs = 15000) ?: return null to "服务器无响应"
        return try {
            val json = JSONObject(body.text)
            if (json.optInt("code", 1) == 0) json.optString("id") to ""
            else null to (json.optString("msg", "创建失败"))
        } catch (_: Throwable) {
            null to "响应解析失败"
        }
    }

    /** 删除自己的歌单（连歌曲文件一起删） */
    fun deletePlaylist(user: String, playlistId: String): String? {
        val url = "${Config.BASE_URL}/delete-playlist?user=${enc(user)}&target=${enc(playlistId)}"
        val body = Http.postBytes(url, ByteArray(0), timeoutMs = 15000) ?: return "服务器无响应"
        return try {
            val json = JSONObject(body.text)
            if (json.optInt("code", 1) == 0) null else json.optString("msg", "删除失败")
        } catch (_: Throwable) {
            "响应解析失败"
        }
    }

    /** 删除自己歌单里的一首歌（传错歌的补救） */
    fun deleteSong(user: String, playlistId: String, fileName: String): String? {
        val url = "${Config.BASE_URL}/delete-song?user=${enc(user)}&target=${enc(playlistId)}&file=${enc(fileName)}"
        val body = Http.postBytes(url, ByteArray(0), timeoutMs = 15000) ?: return "服务器无响应"
        return try {
            val json = JSONObject(body.text)
            if (json.optInt("code", 1) == 0) null else json.optString("msg", "删除失败")
        } catch (_: Throwable) {
            "响应解析失败"
        }
    }

    /** 歌名清洗（与服务器 sanitizeName 对齐，去掉路径/非法字符）。
     *  注意：NUL 要写成 \u0000 —— Android 的 ICU 正则不认 \0 八进制转义（桌面 JVM 认，
     *  真机上一编译正则直接 PatternSyntaxException，实测踩过）。 */
    fun sanitizeSongName(name: String, maxLen: Int = 60): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\u0000\\t]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(maxLen)
}
