package com.example.myapplication12.net

import com.example.myapplication12.core.Config
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** The client only handles catalog entries and job receipts. Audio stays on the server. */
object CloudMusicApi {
    data class Track(val id: Long, val name: String, val artists: String, val album: String) {
        val defaultLabel: String get() = if (artists.isBlank()) name else "$name - $artists"
    }
    data class Source(
        val id: String, val name: String, val qualities: List<String>,
        val playlists: Boolean, val catalog: String,
    )
    data class Catalog(val sources: List<Source>, val defaultId: String)
    data class Job(
        val state: String, val target: String, val current: String, val done: Int, val total: Int,
        val added: Int, val skipped: Int, val failed: Int, val log: List<String>, val sourceName: String,
    )
    class Rejected(message: String) : Exception(message)

    private fun call(path: String, body: String? = null): JSONObject {
        val url = Config.BASE_URL + "/cloud/" + path
        val response = (if (body == null) Http.request(url, timeoutMs = 25000)
            else Http.postText(url, body, timeoutMs = 25000)) ?: throw IOException("暂时连不上云端")
        if (response.code == 404) throw Rejected("服务器尚未更新云端添加功能")
        val json = runCatching { JSONObject(response.text) }.getOrNull()
            ?: throw IOException("云端响应异常")
        if (!response.isOk || json.optInt("code", 1) != 0) throw Rejected(json.optString("msg", "请求失败"))
        return json
    }

    private fun JSONArray.strings() = List(length()) { getString(it) }
    private fun JSONObject.tracks(): List<Track> {
        val array = getJSONArray("tracks")
        return List(array.length()) {
            val t = array.getJSONObject(it)
            Track(t.getLong("id"), t.getString("name"), t.optString("artists"), t.optString("album"))
        }
    }

    private fun readSource(data: JSONObject): Source {
        val id = data.optString("id", "")
        return Source(id, data.getString("name"), data.getJSONArray("qualities").strings(),
            data.optBoolean("playlists", true), data.optString("catalog", id))
    }

    fun sources(): Catalog {
        val data = try { call("sources") } catch (e: Rejected) {
            val legacy = readSource(call("source"))
            if (legacy.qualities.isEmpty()) throw Rejected("云端曲库暂时没有歌曲")
            return Catalog(listOf(legacy), legacy.id)
        }
        val list = data.getJSONArray("sources")
        val choices = List(list.length()) { readSource(list.getJSONObject(it)) }.filter { it.qualities.isNotEmpty() }
        if (choices.isEmpty()) throw Rejected("云端曲库暂时没有可用的音源")
        return Catalog(choices, data.optString("defaultSource", choices.first().id))
    }

    fun source(): Source = readSource(call("source"))
    private fun query(id: String, prefix: String) =
        if (id.isEmpty()) "" else prefix + "source=" + URLEncoder.encode(id, "UTF-8")

    fun search(keyword: String, sourceId: String = "") =
        call("search?q=" + URLEncoder.encode(keyword, "UTF-8") + query(sourceId, "&")).tracks()

    fun playlist(text: String, sourceId: String = ""): Pair<String, List<Track>> {
        val short = Regex("""https?://163cn\.tv/([A-Za-z0-9_-]{1,80})""").find(text)?.groupValues?.get(1)
        val endpoint = if (short != null) "short/$short" else {
            val id = text.trim().toLongOrNull() ?: Regex("""[?&]id=(\d+)""").find(text)?.groupValues?.get(1)?.toLongOrNull()
                ?: throw Rejected("请粘贴网易云歌单链接或输入歌单编号")
            "playlist/$id"
        }
        val data = call(endpoint + query(sourceId, "?"))
        return data.getString("name") to data.tracks()
    }

    fun submit(id: String, user: String, target: String, quality: String, items: List<Pair<Long, String>>, sourceId: String = ""): Job {
        val body = JSONObject().apply {
            put("id", id)
            put("user", user)
            put("target", target)
            put("quality", quality)
            if (sourceId.isNotEmpty()) put("source", sourceId)
            put("items", JSONArray().apply {
                items.forEach { (key, label) -> put(JSONObject().put("id", key).put("label", label)) }
            })
        }
        return job(call("jobs", body.toString()))
    }

    fun status(id: String, after: Int) = job(call("jobs/$id?after=$after"))
    fun cancel(id: String) { call("jobs/$id/cancel", "{}") }

    private fun job(o: JSONObject) = Job(
        o.getString("state"), o.getString("target"), o.optString("current"),
        o.getInt("done"), o.getInt("total"), o.getInt("added"), o.getInt("skipped"),
        o.getInt("failed"), o.getJSONArray("log").strings(), o.optString("sourceName", ""),
    )
}
