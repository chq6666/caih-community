package com.example.myapplication12

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.media.PlayerController as player
import com.example.myapplication12.net.ListenTogether as room
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** A real Android MediaPlayer connected to the same loopback room as the test browser. */
@RunWith(AndroidJUnit4::class)
class RoomBrowserTest {
    private val ins get() = InstrumentationRegistry.getInstrumentation()
    private fun ui(block: () -> Unit) = ins.runOnMainSync(block)
    private fun until(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25000L
        while (SystemClock.elapsedRealtime() < deadline) {
            var done = false
            ui { done = condition() }
            if (done) return
            SystemClock.sleep(60)
        }
        var info = ""
        ui {
            info = "connected=${room.connected} error=${room.lastError}, controller=${room.controller}, " +
                "track=${player.currentIndex} prepared=${player.isPrepared} playing=${player.isPlaying} " +
                "pos=${player.positionSec} loading=${player.isBuffering} messages=${room.messages.size}"
        }
        fail("Timed out waiting for $label ($info)")
    }

    @Test fun chatPlaybackAndRejoin() {
        val args = InstrumentationRegistry.getArguments()
        val id = args.getString("musicRoom").orEmpty()
        assumeTrue(args.getString("musicFixture") == "loopback" && Regex("[A-Z0-9]{6}").matches(id))
        assumeTrue(Config.BASE_URL == "http://127.0.0.1:31415" && BuildConfig.APPLICATION_ID.endsWith(".testplayer"))
        until("loopback library") { player.songs.size >= 2 && !AppController.scanning }
        val previous = player.streamMode
        try {
            ui {
                player.chooseStreamMode("lite")
                room.connectAndJoin(id, "AndroidFixture")
            }
            until("join") { room.roomId == id && room.modern && room.connected && room.users.size == 2 }
            until("browser history") { room.messages.singleOrNull()?.text == "浏览器已就绪 🎶" }
            ui { assertTrue(room.sendChat("手机已加入 🎧")) }
            until("chat acknowledgement") { room.messages.size == 2 && room.messages.all { it.id > 0 } }
            until("browser play") {
                player.currentIndex == 1 && player.isPlaying && !player.isBuffering && player.positionSec > 1.0
            }
            ui { assertTrue(room.sendChat("正在播放第二首")) }
            until("browser pause and seek") { !player.isPlaying && abs(player.positionSec - 21.0) < 0.6 }
            ui {
                player.resume()
                AppController.onUserTransportAction()
            }
            until("local resume") { player.isPlaying && player.positionSec > 22.0 && room.isController }
            ui { assertTrue(room.sendChat("手机继续播放")) }
            until("browser rejoin") {
                room.messages.count { it.text == "网页断线待发" } == 1 && room.users.size == 2
            }
            ui {
                assertTrue(player.isPlaying)
                assertTrue(room.sendChat("已收到重连消息"))
                room.retry()
            }
            until("phone rejoin") {
                room.connected && room.users.size == 2 && room.messages.any { it.text == "已收到重连消息" && it.id > 0 }
            }
            until("playback after reconnection") { player.isPlaying && player.positionSec > 26.0 }
            ui {
                assertEquals(1, room.messages.count { it.text == "网页断线待发" })
                assertEquals(1, room.messages.count { it.text == "手机已加入 🎧" })
                assertFalse(room.messages.any { it.id <= 0 })
                player.pause()
                AppController.onUserTransportAction()
            }
            until("final pause") { !player.isPlaying && room.isController }
            SystemClock.sleep(450)
            ui { assertTrue(room.sendChat("安卓暂停 " + (player.positionSec * 1000).toLong())) }
            until("pause confirmed") { room.messages.any { it.text == "网页确认暂停" } }
        } finally {
            ui {
                room.leave()
                player.pause()
                player.chooseStreamMode(previous)
            }
        }
    }
}
