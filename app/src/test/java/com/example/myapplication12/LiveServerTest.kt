package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.core.DiscoveryResult
import com.example.myapplication12.core.StopReason
import com.example.myapplication12.media.TagReader
import com.example.myapplication12.net.Http
import com.example.myapplication12.net.PlaylistApi
import com.example.myapplication12.net.WebSocketClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 对配置的服务端执行集成测试。
 *
 * 服务端不可达时用 Assume 跳过（不阻塞 CI）；可达时就实打实地验证：
 *   · 歌单探测（music → music1 → … 到第一次失败/空歌单停止）
 *   · 1MB Range + 内嵌标签解析（封面/歌词）
 *   · WebSocket 一起听：join → joined → users → sync 广播
 */
class LiveServerTest {
    @org.junit.Before
    fun onlyLocalFixture() {
        assumeTrue("只对显式启用的回环测试服务运行", Config.BASE_URL == "http://127.0.0.1:31415")
    }


    private fun serverReachable(): String? =
        Http.getText("${Config.BASE_URL}/music-list/${Config.PLAYLIST_PREFIX}", timeoutMs = 8000)

    @Test
    fun `playlist discovery walks music music1 music2 until it stops`() {
        assumeTrue("后端不可达，跳过实网测试", serverReachable() != null)

        val result: DiscoveryResult = PlaylistApi.discover()

        assertTrue("至少应探测到 1 个歌单", result.playlists.isNotEmpty())
        assertEquals(Config.PLAYLIST_PREFIX, result.playlists[0].id)
        result.playlists.forEachIndexed { i, playlist ->
            assertEquals(PlaylistApi.playlistIdAt(i), playlist.id)
            assertTrue("探测到的歌单不应为空：${playlist.id}", playlist.songs.isNotEmpty())
            // 默认名字 = 文件夹名
            assertEquals(playlist.id, playlist.name)
        }
        assertTrue(
            "应当在请求失败/空歌单/上限处停止，而不是一直探下去",
            result.stopReason == StopReason.EMPTY_PLAYLIST ||
                result.stopReason == StopReason.REQUEST_FAILED ||
                result.playlists.size == Config.PLAYLIST_SCAN_LIMIT,
        )
        println("[live] 探测到歌单: " + result.playlists.map { "${it.id}(${it.songs.size})" } +
            "，停止原因=" + result.stopReason + "，最后一次探测=" + result.probed.last())
    }

    @Test
    fun `real mp3 tags are parsed from a ranged request`() {
        val html = serverReachable()
        assumeTrue("后端不可达，跳过实网测试", html != null)

        val songs = PlaylistApi.parseSongs(html!!)
        assertTrue("music 歌单应有歌曲", songs.isNotEmpty())

        var parsed = 0
        var covers = 0
        var lyrics = 0
        songs.take(6).forEach { song ->
            val bytes = Http.getBytes(song.url, Config.METADATA_RANGE_BYTES, timeoutMs = 30000)
            assertNotNull("应能取到前 1MB：${song.name}", bytes)
            val tags = TagReader.read(bytes!!)
            parsed++
            if (tags.cover != null && tags.cover!!.isNotEmpty()) covers++
            if (tags.lyrics != null && tags.lyrics!!.isNotEmpty()) lyrics++
            println(
                "[live] ${song.name}: 容器=${song.extension} 字节=${bytes.size} " +
                    "封面=${tags.cover?.size ?: 0}B 歌词=${tags.lyrics?.length ?: 0}字",
            )
        }
        assertEquals(parsed, songs.take(6).size)
        assertTrue("至少一首歌应解析出内嵌封面", covers > 0)
        println("[live] 前 $parsed 首：封面 $covers 首，歌词 $lyrics 首")
    }

    @Test
    fun `listen together room join users and sync`() {
        assumeTrue("后端不可达，跳过实网测试", serverReachable() != null)

        val a = Collecting("A")
        val b = Collecting("B")
        try {
            // ---- A 创建房间 ----
            a.client.connect()
            assertTrue("A 应能连上 ${Config.WS_URL}", a.opened.await(15, TimeUnit.SECONDS))
            a.client.send("""{"type":"join","userId":"测试A"}""")

            val joinedA = a.awaitMessage("joined", 15_000)
            assertNotNull("A 应收到 joined", joinedA)
            val roomId = Regex(""""roomId"\s*:\s*"([A-Z0-9]{4,8})"""").find(joinedA!!)?.groupValues?.get(1)
            assertNotNull("joined 里应带房间码：$joinedA", roomId)
            println("[live] 房间码=$roomId，joined=$joinedA")

            // ---- B 加入同一房间 ----
            b.client.connect()
            assertTrue("B 应能连上", b.opened.await(15, TimeUnit.SECONDS))
            b.client.send("""{"type":"join","roomId":"$roomId","userId":"测试B"}""")
            assertNotNull("B 应收到 joined", b.awaitMessage("joined", 15_000))

            // ---- 服务端应把成员列表推给 A（2 人）----
            val usersMsg = a.awaitUsers(2, 15_000)
            assertNotNull("A 应收到含 2 名成员的 users 广播", usersMsg)
            println("[live] users=$usersMsg")

            // ---- A 广播播放状态，B 应收到 ----
            a.client.send(
                """{"type":"sync","state":{"playlistId":"music","index":3,"time":12.5,"playing":true,"rate":1.25}}""",
            )
            val sync = b.awaitMessage("sync", 15_000)
            assertNotNull("B 应收到 sync 广播", sync)
            assertTrue("sync 应带上歌词… 播放状态：$sync", sync!!.contains("12.5"))
            assertTrue("sync 应带倍速：$sync", sync.contains("1.25"))
            println("[live] sync=$sync")

            // ---- 离开房间 ----
            b.client.send("""{"type":"leave"}""")
            assertNotNull("B 应收到 left 之外的广播或直接关闭", b.awaitMessage("left", 8_000))
        } finally {
            a.client.close()
            b.client.close()
        }
    }

    /**
     * 回归测试：应用现在是“握手成功的同一个线程里立刻发 join”。
     * 之前是 post 到主线程再发，中间的空窗期会出现“连接已建立但 join 发送失败”。
     */
    @Test
    fun `join sent inside onOpen callback is delivered`() {
        assumeTrue("后端不可达，跳过实网测试", serverReachable() != null)

        val joined = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<String>()
        var sendOk = false
        var roomId: String? = null

        lateinit var socket: WebSocketClient
        socket = WebSocketClient(Config.WS_URL, object : WebSocketClient.Listener {
            override fun onOpen() {
                // 与 ListenTogether.connectInternal 里的写法一致：不绕主线程，直接发
                sendOk = socket.send("""{"type":"join","userId":"onOpen发送者"}""")
            }

            override fun onText(text: String) {
                if (text.contains("\"type\":\"joined\"")) {
                    roomId = Regex(""""roomId"\s*:\s*"([A-Z0-9]{4,8})"""").find(text)?.groupValues?.get(1)
                    joined.countDown()
                }
            }

            override fun onClosed(code: Int, reason: String) {
                errors.add("closed=$code")
            }

            override fun onFailure(error: Throwable) {
                errors.add("failure=${error.message}")
                joined.countDown()
            }
        })

        socket.connect()
        assertTrue("onOpen 里发送 join 应当成立（失败原因：${socket.sendError}）", joined.await(15, TimeUnit.SECONDS) && sendOk)
        assertNotNull("应收到 joined，错误：$errors", roomId)
        println("[live] onOpen 内发送 join 成功，房间码=$roomId")
        socket.close()
    }

    private class Collecting(name: String) {
        val client = WebSocketClient(Config.WS_URL, object : WebSocketClient.Listener {
            override fun onOpen() {
                opened.countDown()
            }

            override fun onText(text: String) {
                messages.add(text)
            }

            override fun onClosed(code: Int, reason: String) {
                closed.countDown()
            }

            override fun onFailure(error: Throwable) {
                errors.add(error)
                closed.countDown()
            }
        })
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<Throwable>()

        init {
            println("[live] 客户端 $name")
        }

        fun awaitMessage(type: String, timeoutMs: Long): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                messages.firstOrNull { it.contains("\"type\":\"$type\"") }?.let { return it }
                Thread.sleep(50)
            }
            return null
        }

        /** users 广播会随着成员变化多次推送，这里等“至少 minMembers 人”的那一条 */
        fun awaitUsers(minMembers: Int, timeoutMs: Long): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                messages.firstOrNull {
                    it.contains("\"type\":\"users\"") &&
                        Regex("\"id\"").findAll(it).count() >= minMembers
                }?.let { return it }
                Thread.sleep(50)
            }
            return null
        }
    }
}
