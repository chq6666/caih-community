package com.example.myapplication12

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.OnlineMusic
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.net.CloudMusicApi
import com.example.myapplication12.net.ListenTogether
import com.example.myapplication12.net.ServerApi
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Explicit opt-in: run only against the loopback fixture in tools/local-music-check.js. */
@RunWith(AndroidJUnit4::class)
class LocalWorkflowTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun ui(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun awaitUi(info: String, test: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 15000L
        while (SystemClock.elapsedRealtime() < until) {
            var passed = false
            ui { passed = test() }
            if (passed) return
            SystemClock.sleep(80)
        }
        fail("Timed out waiting for $info")
    }

    @Test fun libraryChatImportAndSwitchAreIsolated() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("musicFixture") == "loopback")
        val origin = "http://127.0.0.1:31415"
        val other = "http://localhost:31415"
        val preset = Config.defaultServer
        assumeTrue(preset.isEmpty() || (BuildConfig.APPLICATION_ID.endsWith(".testplayer") && preset == origin))
        val initial = AppController.serverAddress
        assumeTrue(initial == preset || initial == origin || initial == other)
        try {
            ui {
                assertFalse(AppController.switchServer("https://host:99999"))
                assertEquals(initial, AppController.serverAddress)
                assertTrue(AppController.switchServer(origin + "/"))
                assertEquals(origin, Config.BASE_URL)
                assertEquals("ws://127.0.0.1:31415/listen", Config.WS_URL)
            }
            val capabilities = ServerApi.probe(origin)
            assertTrue(capabilities.startsWith("连接成功"))
            assertTrue(capabilities, capabilities.contains("共享上限"))
            assertTrue(capabilities, capabilities.contains("压缩") || capabilities.contains("转码"))
            awaitUi("fixture library") { PlayerController.currentSong?.compactTags == true && !AppController.scanning }
            val originalName = OnlineMusic.userId
            ui {
                assertTrue(AppController.buildShareLink().startsWith("$origin/"))
                assertNotNull(AppController.parseDeepLink(Uri.parse("$origin/?room=ABCDEF")))
                assertNull(AppController.parseDeepLink(Uri.parse("$other/?room=ABCDEF")))
                assertEquals("ABCDEF", AppController.invitationCode("$origin/?p=music&room=abcdef"))
                assertEquals("ABCDEF", AppController.invitationCode("  abcdef "))
                assertNull(AppController.invitationCode("$other/?room=ABCDEF"))
                assertNull(AppController.invitationCode("$origin/?p=music"))
                assertNull(AppController.invitationCode("$origin/?room=ab/cde"))
                ListenTogether.connectAndJoin(null, "AndroidFixture")
            }
            awaitUi("room join") { ListenTogether.connected && ListenTogether.modern }
            ui {
                assertTrue(ListenTogether.sendChat("同步测试 🎧"))
                assertTrue(AppController.buildInviteLink().startsWith("$origin/?room="))
            }
            awaitUi("chat acknowledgement") {
                ListenTogether.messages.singleOrNull()?.let { it.id > 0 && it.text == "同步测试 🎧" } == true
            }
            val source = CloudMusicApi.source()
            assertEquals("云端测试曲库", source.name)
            val track = CloudMusicApi.search("星辰").single()
            val jobId = UUID.randomUUID().toString()
            var job = CloudMusicApi.submit(jobId, originalName, "music", source.qualities.first(),
                listOf(track.id to track.defaultLabel))
            val limit = SystemClock.elapsedRealtime() + 25000L
            while (job.state != "done" && SystemClock.elapsedRealtime() < limit) {
                SystemClock.sleep(250)
                job = CloudMusicApi.status(jobId, 0)
            }
            assertEquals("done", job.state)
            assertEquals(1, job.added + job.skipped)
            assertEquals(0, job.failed)
            ui {
                OnlineMusic.keyword = "should disappear"
                AppController.prefs.cloudJob = jobId
                assertTrue(AppController.switchServer(other))
                assertEquals(other, AppController.prefs.server)
                assertTrue(AppController.playlists.isEmpty())
                assertNull(PlayerController.currentSong)
                assertNull(ListenTogether.roomId)
                assertTrue(ListenTogether.messages.isEmpty())
                assertNull(AppController.prefs.cloudJob)
                assertTrue(OnlineMusic.keyword.isEmpty())
                AppController.prefs.listenUserId = "another user"
                assertTrue(AppController.switchServer(origin))
                assertEquals(originalName, OnlineMusic.userId)
            }
            awaitUi("receipt restored on the original host") {
                OnlineMusic.batchSummary.startsWith("完成") && AppController.prefs.cloudJob == null
            }
        } finally {
            ui {
                ListenTogether.leave()
                AppController.switchServer(preset)
                assertNull(AppController.prefs.server)
                if (preset.isEmpty()) {
                    assertEquals("", Config.WS_URL)
                    assertTrue(AppController.playlists.isEmpty())
                    assertFalse(AppController.scanning)
                    assertEquals("", OnlineMusic.userId)
                }
            }
        }
    }
}
