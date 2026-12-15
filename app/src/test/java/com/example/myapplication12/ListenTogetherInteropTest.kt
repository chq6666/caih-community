package com.example.myapplication12

import com.example.myapplication12.core.Config
import com.example.myapplication12.core.RemoteState
import com.example.myapplication12.core.RemoteSyncPolicy
import com.example.myapplication12.net.Http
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
 * 一起听「网页 ↔ APP 互通」的回归测试。
 *
 * 被测的 BUG：网页开始播放，APP 却自动暂停 —— 不是没加载出来，就是加载出来的那一秒就暂停了。
 *
 * 根因（由 howler 2.2.3 源码 + 线上 index.html 的推送时序共同确定）：
 *   · 网页只在“用户操作后 250ms / 切歌后 600ms”采样一次状态，采样值是 `sound.playing()`；
 *   · Howler 里 `playing()` 返回 `!_paused`，而音频没 load 完时 `play()` 只是把播放排进队列
 *     （`if ("loaded" !== state) { queue.push(...); return }`），`_paused` 仍是 true，
 *     `seek()` 也还是 0；
 *   · 于是网页在“正要开始播放”的时候发出去的是 `{index, time:0, playing:false}`，
 *     而且**没有**在真正开始播放（onplay）时补发 —— 这个错状态会一直留在房间里。
 *
 * APP 原来照单全收 → `autoplay=false` 加载 → 一直暂停。
 * 修法见 [RemoteSyncPolicy]（“没有播放进度的 false”判定为对端正在加载）。
 */
class ListenTogetherInteropTest {

    // ------------------------------------------------ 线上网页真实报文（逐字抄自 index.html 的 pushState）

    /**
     * 部署中的网页点歌后 600ms 发出来的报文：
     * `playing: !!(sound && sound.playing())` 在音频未 load 完时是 false，
     * `time: sound ? (sound.seek() || 0) : 0` 是 0。
     */
    private fun webLoadingSample(index: Int) =
        """{"type":"sync","state":{"playlistId":"music","index":$index,"time":0,"playing":false,"rate":1}}"""

    /** 对端真的按了暂停：状态里带着真实播放进度（没播过就不可能有进度） */
    private fun webPauseSample(index: Int, time: Double) =
        """{"type":"sync","state":{"playlistId":"music","index":$index,"time":$time,"playing":false,"rate":1}}"""

    // ---------------------------------------------------------------- 纯策略：网页加载期的样本必须按“播放”处理

    @Test
    fun `web loading sample playing false time 0 must start playback not pause`() {
        val state = RemoteState(
            playlistId = "music",
            index = 12,
            time = 0.0,
            playing = false, // ← 网页在加载期采样到的就是这个
            rate = 1f,
            ts = System.currentTimeMillis(),
        )
        val local = RemoteSyncPolicy.Local(index = 0, isPlaying = false, positionSec = 0.0)

        assertEquals(
            "网页正在加载新歌时发出的 playing=false 不能被当成暂停",
            RemoteSyncPolicy.Decision.PLAY,
            RemoteSyncPolicy.decide(state, local),
        )
    }

    @Test
    fun `same index re-click while idle is also treated as play`() {
        // 用户在网页重复点同一首歌（或点播放按钮时音频还没 load 完）：同样是 time=0/playing=false
        val state = RemoteState("music", 7, 0.0, playing = false, rate = 1f, ts = 1_000)
        val local = RemoteSyncPolicy.Local(index = 7, isPlaying = false, positionSec = 0.0)
        assertEquals(RemoteSyncPolicy.Decision.PLAY, RemoteSyncPolicy.decide(state, local))
    }

    @Test
    fun `genuine pause with progress is honored`() {
        val state = RemoteState("music", 7, 42.5, playing = false, rate = 1f, ts = 2_000)
        val local = RemoteSyncPolicy.Local(index = 7, isPlaying = true, positionSec = 42.6)
        assertEquals(RemoteSyncPolicy.Decision.PAUSE, RemoteSyncPolicy.decide(state, local))
    }

    @Test
    fun `playing true always means play`() {
        val state = RemoteState("music", 3, 12.0, playing = true, rate = 1.25f, ts = 3_000)
        val local = RemoteSyncPolicy.Local(index = 3, isPlaying = false, positionSec = 0.0)
        assertEquals(RemoteSyncPolicy.Decision.PLAY, RemoteSyncPolicy.decide(state, local))
    }

    /**
     * 反向回声：本机已经在播这首歌（对端正在跟随我们），对端 load 完前那次采样回来的
     * `playing=false, time=0` 不能把我们按停，也不能让我们跳回开头。
     */
    @Test
    fun `peer catch-up echo must not pause or restart local playback`() {
        val state = RemoteState("music", 12, 0.0, playing = false, rate = 1f, ts = 4_000)
        val local = RemoteSyncPolicy.Local(index = 12, isPlaying = true, positionSec = 45.0)
        assertEquals(
            RemoteSyncPolicy.Decision.IGNORE_LOAD_ECHO,
            RemoteSyncPolicy.decide(state, local),
        )
    }

    /**
     * 本地刚放到 0.x 秒（还在 1.2s 对齐容差内）：按播放处理也不会触发多余的 seek，
     * 不会出现“刚开头就跳回去”的观感。
     */
    @Test
    fun `early local position stays inside seek tolerance`() {
        val state = RemoteState("music", 12, 0.0, playing = false, rate = 1f, ts = 5_000)
        val local = RemoteSyncPolicy.Local(index = 12, isPlaying = true, positionSec = 0.8)
        assertEquals(RemoteSyncPolicy.Decision.PLAY, RemoteSyncPolicy.decide(state, local))
        assertTrue(
            "0.8s 与目标 0s 的差必须小于对齐容差 1.2s",
            Math.abs(local.positionSec - state.time) < 1.2,
        )
    }

    // ------------------------------------------------- 第二轮反馈：切歌后“一直跳回开头 + 停住”

    /**
     * 用户刚点了新歌（#8），而对端还停在旧歌（#3）的 42s 上暂停着。
     * 它那条 `playing=false` 不能把用户刚点的歌丢掉、跳回旧歌停住 —— 这是“切歌之后一直暂停”的真凶之一。
     */
    @Test
    fun `pause of another song must not abandon the song the user just picked`() {
        val state = RemoteState("music", 3, 42.0, playing = false, rate = 1f, ts = 9_000)
        val local = RemoteSyncPolicy.Local(index = 8, isPlaying = true, positionSec = 1.5)
        assertEquals(
            RemoteSyncPolicy.Decision.IGNORE_OTHER_SONG_PAUSE,
            RemoteSyncPolicy.decide(state, local),
        )
    }

    /**
     * 反过来：对端在**另一首歌上加载**（time=0）仍然是“它开始放新歌了”，必须跟着切 ——
     * “别的歌的暂停要忽略”这条规则绝不能把主修复（网页一播 APP 就跟着播）吃掉。
     */
    @Test
    fun `load sample on another song still means follow and play`() {
        val state = RemoteState("music", 12, 0.0, playing = false, rate = 1f, ts = 9_500)
        val local = RemoteSyncPolicy.Local(index = 0, isPlaying = false, positionSec = 0.0)
        assertEquals(RemoteSyncPolicy.Decision.PLAY, RemoteSyncPolicy.decide(state, local))
    }

    @Test
    fun `seek rules never drag local playback back to the very beginning`() {
        assertTrue("对端拖进度到 20s 属于正常对齐", RemoteSyncPolicy.shouldSeek(20.0, 45.0))
        assertTrue("对端在我们后面但已播了一会儿：往前对齐", RemoteSyncPolicy.shouldSeek(30.0, 5.0))
        assertTrue("对端跑到前面：往后追", RemoteSyncPolicy.shouldSeek(50.0, 5.0))
        assertTrue("容差内不动", !RemoteSyncPolicy.shouldSeek(45.5, 45.0))
        assertTrue(
            "对端还停在开头（time<1s）时绝不能把本机拖回 0",
            !RemoteSyncPolicy.shouldSeek(0.0, 45.0),
        )
        assertTrue("同理 0.5s 也不行", !RemoteSyncPolicy.shouldSeek(0.5, 45.0))
    }

    /**
     * 复现用户看到的“一直跳回最开始播放，再暂停，再跳回去”：
     * 对端反复发“刚开始”的状态（加载期采样 / 刚起播），按新规则模拟 50 轮，
     * 断言本机进度只前进、不回退，也不会被按停。
     */
    @Test
    fun `repeated peer fresh-start states never drag local playback back to zero`() {
        var position = 45.0
        var playing = true
        repeat(50) { round ->
            val state = if (round % 2 == 0) {
                // 加载期采样：网页确实会发出这种（Howler 没 load 完 → playing()=false、seek()=0）
                RemoteState("music", 12, 0.0, playing = false, rate = 1f, ts = 1_000L + round)
            } else {
                // 对端刚开始播：playing=true 但进度还是 0
                RemoteState("music", 12, 0.0, playing = true, rate = 1f, ts = 1_000L + round)
            }
            val decision = RemoteSyncPolicy.decide(
                state,
                RemoteSyncPolicy.Local(index = 12, isPlaying = playing, positionSec = position),
            )
            assertTrue("第 $round 轮被按停了（$decision）", decision != RemoteSyncPolicy.Decision.PAUSE)
            if (RemoteSyncPolicy.shouldSeek(state.time, position)) position = state.time
            assertTrue("第 $round 轮把进度拖回了 $position", position >= 45.0)
            position += 1.0 // 正常播放继续前进
        }
        assertTrue("50 轮之后应当仍在播放", playing)
    }

    // ------------------------------------------------------------------------ 实网：真服务器上的报文往返

    private fun serverReachable(): Boolean =
        Config.BASE_URL == "http://127.0.0.1:31415" && Http.getText("${Config.BASE_URL}/music-list/${Config.PLAYLIST_PREFIX}", timeoutMs = 8000) != null

    /**
     * 把线上网页那两条报文原样发给真服务端，再从“APP 那一侧”收回来，
     * 确认 1) 服务端确实原样转发 `time=0/playing=false`；2) 按新策略 APP 会去播放。
     */
    @Test
    fun `deployed web payload round trip through server is interpreted as play`() {
        assumeTrue("后端不可达，跳过实网测试", serverReachable())

        val web = Peer("web")
        val app = Peer("app")
        try {
            web.client.connect()
            assertTrue("网页端应能连上 ${Config.WS_URL}", web.opened.await(15, TimeUnit.SECONDS))
            web.client.send("""{"type":"join","userId":"互通测试-网页"}""")
            val joined = web.awaitType("joined", 15_000)
            assertNotNull("网页端应收到 joined", joined)
            val roomId = Regex(""""roomId"\s*:\s*"([A-Z0-9]{4,8})"""").find(joined!!)?.groupValues?.get(1)
            assertNotNull("joined 里应带房间码：$joined", roomId)

            app.client.connect()
            assertTrue("APP 端应能连上", app.opened.await(15, TimeUnit.SECONDS))
            app.client.send("""{"type":"join","roomId":"$roomId","userId":"互通测试-APP"}""")
            assertNotNull("APP 端应收到 joined", app.awaitType("joined", 15_000))

            // ---- 网页：点歌后 600ms 的那条报文（音频还没 load 完）----
            web.client.send(webLoadingSample(12))
            val sync = app.awaitType("sync", 15_000)
            assertNotNull("APP 端应收到网页的 sync 广播", sync)
            println("[interop] 网页点歌后 APP 端实收：$sync")

            assertEquals("服务端应原样转发播放状态", false, boolOf(sync!!, "playing"))
            assertEquals(0.0, numOf(sync, "time"), 0.001)
            assertEquals(12, numOf(sync, "index").toInt())

            val state = RemoteState(
                playlistId = "music",
                index = numOf(sync, "index").toInt(),
                time = numOf(sync, "time"),
                playing = boolOf(sync, "playing"),
                rate = numOf(sync, "rate").toFloat(),
                ts = System.currentTimeMillis(),
            )
            val local = RemoteSyncPolicy.Local(index = 0, isPlaying = false, positionSec = 0.0)
            assertEquals(
                "APP 必须把这条报文当成“网页正在加载这首新歌”并开始播放，而不是暂停",
                RemoteSyncPolicy.Decision.PLAY,
                RemoteSyncPolicy.decide(state, local),
            )

            // ---- 网页：用户真的按了暂停（带进度）----
            web.client.send(webPauseSample(12, 42.5))
            val pause = app.awaitTypeTimes("sync", 2, 15_000)
            assertNotNull("APP 端应收到第二条 sync", pause)
            println("[interop] 网页暂停后 APP 端实收：$pause")
            val pauseState = RemoteState(
                playlistId = "music",
                index = numOf(pause!!, "index").toInt(),
                time = numOf(pause, "time"),
                playing = boolOf(pause, "playing"),
                rate = numOf(pause, "rate").toFloat(),
                ts = System.currentTimeMillis(),
            )
            assertEquals(
                "带真实进度的 playing=false 才是真暂停，必须照做",
                RemoteSyncPolicy.Decision.PAUSE,
                RemoteSyncPolicy.decide(pauseState, RemoteSyncPolicy.Local(12, isPlaying = true, positionSec = 42.5)),
            )
        } finally {
            web.client.close()
            app.client.close()
        }
    }

    private class Peer(name: String) {
        val client = WebSocketClient(Config.WS_URL, object : WebSocketClient.Listener {
            override fun onOpen() = opened.countDown()
            override fun onText(text: String) {
                messages.add(text)
            }

            override fun onClosed(code: Int, reason: String) = Unit
            override fun onFailure(error: Throwable) = Unit
        })
        val opened = CountDownLatch(1)
        val messages = CopyOnWriteArrayList<String>()

        init {
            println("[interop] 客户端 $name")
        }

        fun awaitType(type: String, timeoutMs: Long): String? = awaitTypeTimes(type, 1, timeoutMs)

        /** 等到第 n 条该类型的消息（用于“同一房间里的第二条 sync”） */
        fun awaitTypeTimes(type: String, n: Int, timeoutMs: Long): String? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val matched = messages.filter { it.contains("\"type\":\"$type\"") }
                if (matched.size >= n) return matched[n - 1]
                Thread.sleep(50)
            }
            return null
        }
    }

    // 单测环境里 android.jar 的 org.json 是桩实现，这里用正则从报文里取值（与 LiveServerTest 一致）
    private fun numOf(json: String, key: String): Double =
        Regex("\"$key\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)")
            .find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN

    private fun boolOf(json: String, key: String): Boolean =
        Regex("\"$key\"\\s*:\\s*(true|false)").find(json)?.groupValues?.get(1) == "true"
}
