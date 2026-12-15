package com.example.myapplication12

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.core.Prefs
import com.example.myapplication12.core.Song
import com.example.myapplication12.media.PlaybackCache as cache
import com.example.myapplication12.media.PlaybackService
import com.example.myapplication12.media.PlayerController as player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Only the isolated .testplayer and the synthetic, silent tools/local-music-check.js library. */
@RunWith(AndroidJUnit4::class)
class PlaybackCacheTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    // Propagate assertions to JUnit instead of throwing them on the application's main looper.
    private fun <T> ui(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun await(label: String, timeout: Long = 25_000L, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < deadline) {
            if (ui(ready)) return
            SystemClock.sleep(60)
        }
        val state = ui {
            "mode=${player.streamMode} position=${player.positionSec} playing=${player.isPlaying} " +
                "prepared=${player.isPrepared} error=${player.lastError} enabled=${cache.enabled} " +
                "local=${cache.usingLocal} writing=${cache.writing} loading=${cache.loading} " +
                "clearing=${cache.clearing} count=${cache.count} bytes=${cache.bytes}"
        }
        fail("Timed out waiting for $label ($state)")
    }

    private fun assertSetting(enabled: Boolean) = ui {
        assertEquals(enabled, cache.enabled)
        assertEquals(enabled, AppController.prefs.audioCacheEnabled)
        assertEquals(enabled, Prefs(instrumentation.targetContext).audioCacheEnabled)
    }

    private fun clearAndCheck(song: Song) {
        ui { cache.clear() }
        await("cache clear") {
            !cache.clearing && !cache.loading && !cache.writing && cache.count == 0 && cache.bytes == 0L
        }
        ui { cache.refresh() }
        await("empty disk inventory") { !cache.loading && !cache.clearing }
        ui {
            assertEquals(0, cache.count)
            assertEquals(0L, cache.bytes)
            assertFalse(cache.isCached(song))
        }
    }

    private fun play(song: Song, mode: String, local: Boolean) {
        ui {
            player.chooseStreamMode(mode)
            player.play(song.index)
        }
        await("$mode playback") {
            player.currentSong == song && player.isPrepared && player.isPlaying &&
                !player.isBuffering && player.positionSec > 0.35
        }
        ui {
            assertTrue("expected a full minute of test audio", player.durationSec in 58.0..62.0)
            assertEquals("unexpected $mode playback source", local, cache.usingLocal)
        }
    }

    private fun cacheOneTrack(song: Song) {
        play(song, "lite", local = false)
        await("completed audio file", 70_000L) {
            cache.isCached(song) && cache.count == 1 && cache.bytes > 0L && !cache.writing
        }
        ui {
            player.release()
            cache.refresh()
        }
        await("completed file after player release") {
            !cache.loading && cache.count == 1 && cache.bytes > 0L && cache.isCached(song)
        }
    }

    private fun requireFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("musicFixture") == "loopback")
        assumeTrue(BuildConfig.APPLICATION_ID.endsWith(".testplayer"))
        assumeTrue(ui { Config.BASE_URL == "http://127.0.0.1:31415" })
    }

    /** Run twice, removing only the fixture's adb reverse mapping between processes. */
    @Test fun coldRestart() {
        requireFixture()
        val phase = InstrumentationRegistry.getArguments().getString("cacheStage")
        assumeTrue(phase == "online" || phase == "offline")
        val song = awaitSong()
        if (phase == "online") {
            clearAndCheck(song)
            ui { cache.changeLimitMb(3584) }
            await("custom capacity") { cache.limitMb == 3584 && !cache.resizing }
            ui { cache.setEnabled(true) }
            play(song, "original", local = false)
            await("MP3 and embedded lyrics") {
                cache.isCached(song) && !cache.writing && AppController.lyrics.isNotEmpty()
            }
            await("saved tag data") {
                instrumentation.targetContext.cacheDir.resolve("played-v1")
                    .listFiles().orEmpty().any { it.extension == "tags" && it.length() > 0 }
            }
            ui { player.release(); PlaybackService.stop(instrumentation.targetContext) }
        } else {
            try {
                assertSetting(true)
                ui {
                    assertEquals(3584, cache.limitMb)
                    assertEquals(3584, Prefs(instrumentation.targetContext).audioCacheLimitMb)
                    assertEquals("original", player.streamMode)
                    assertTrue(AppController.scanHint.contains("离线"))
                    assertEquals(2, player.songs.size)
                    assertTrue(cache.isCached(song))
                }
                play(song, "original", local = true)
                await("offline lyrics") { AppController.lyrics.isNotEmpty() }
                ui { player.seekTo(38.0) }
                await("offline seek") { player.isPlaying && player.positionSec > 38.4 }
                ui { player.release(); cache.setEnabled(false) }
                await("disabled audio retains list") { player.songs.size == 2 && !cache.isCached(song) }
                ui { cache.setEnabled(true) }
                await("restored offline listing") { player.songs.size == 2 && cache.isCached(song) }
                play(ui { player.songs.first() }, "original", local = true)
                val position = ui { player.positionSec }
                ui { cache.changeLimitMb(1) }
                await("evicted after lowering limit") { !cache.resizing && cache.count == 0 && cache.bytes == 0L }
                await("local playback survives eviction") { player.isPlaying && player.positionSec > position + 0.6 }
                ui { player.release() }
                clearAndCheck(song)
                await("cleared offline listing") { player.songs.isEmpty() }
            } finally {
                ui {
                    player.release()
                    cache.setEnabled(false)
                    cache.changeLimitMb(2048)
                    player.chooseStreamMode("lite")
                    PlaybackService.stop(instrumentation.targetContext)
                }
            }
        }
    }

    @Test fun serverCompressedReplay() {
        requireFixture()
        val phase = InstrumentationRegistry.getArguments().getString("offlineStage")
        assumeTrue(phase == "lite" || phase == "liteOffline")
        val a = awaitSong()
        val b = ui { player.songs[1] }
        if (phase == "lite") {
            clearAndCheck(a)
            ui { cache.setEnabled(true) }
            play(a, "lite", local = false)
            await("first AAC") { cache.isCached(a) && !cache.writing }
            play(b, "lite", local = false)
            await("second AAC") { cache.isCached(b) && !cache.writing && cache.count == 2 }
            disconnectFixture()
            ui { player.prev() }
            await("AAC replay after disconnection") {
                player.currentSong == a && cache.usingLocal && !cache.usingPartial && player.positionSec > 0.5
            }
            ui { player.release(); PlaybackService.stop(instrumentation.targetContext) }
        } else {
            ui {
                assertTrue(AppController.offlineLibrary)
                assertEquals(2, player.songs.size)
                assertEquals(2, cache.count)
                assertEquals("lite", player.streamMode)
            }
            play(a, "lite", local = true)
            // A quality change while offline must not make the only available copy disappear.
            play(b, "original", local = true)
            ui { player.prev() }
            await("offline previous AAC after quality change") {
                player.currentSong == a && cache.usingLocal && player.isPlaying && player.positionSec > 0.5
            }
            ui {
                player.release()
                cache.setEnabled(false)
                player.chooseStreamMode("lite")
                PlaybackService.stop(instrumentation.targetContext)
            }
            clearAndCheck(a)
        }
    }

    /** The host only disconnects adb's loopback mapping. No phone-wide network toggles. */
    private fun disconnectFixture() {
        val gate = instrumentation.targetContext.cacheDir.resolve("fixture-disconnect")
        gate.writeText("ready")
        await("test server disconnected") { !gate.exists() }
    }

    @Test fun streamingPreviousAndLibraryRestoration() {
        requireFixture()
        val phase = InstrumentationRegistry.getArguments().getString("offlineStage")
        assumeTrue(phase in listOf("seed", "restart", "listError", "indexError", "partial"))
        val first = awaitSong()
        val id = "yhDemo_public"
        await("library selection") { AppController.loadingPlaylistId == null && !AppController.scanning }
        if (phase == "partial") {
            clearAndCheck(first)
            ui { cache.setEnabled(true); AppController.selectPlaylist("music") }
            await("original queue") { AppController.loadingPlaylistId == null && AppController.selectedPlaylistId == "music" }
            val song = ui { player.songs.first() }
            play(song, "original", local = false)
            await("contiguous prefix") { cache.writing && cache.bytes > 65536 }
            disconnectFixture()
            ui { player.next() }
            await("saved prefix") { cache.isPartial(song) }
            ui { player.prev() }
            await("previous partial playback") { player.isPlaying && cache.usingPartial && player.positionSec > 0.35 }
            ui {
                assertFalse(cache.isCached(song))
                assertEquals(0, cache.count)
                player.release()
                cache.setEnabled(false)
                player.chooseStreamMode("lite")
                PlaybackService.stop(instrumentation.targetContext)
            }
            clearAndCheck(song)
            return
        }
        ui {
            assertTrue(AppController.playlists.any { it.id == "music" })
            assertTrue(AppController.playlists.any { it.id == id })
        }
        if (phase == "seed") {
            clearAndCheck(first)
            ui {
                cache.setEnabled(true)
                AppController.selectPlaylist("music")
            }
            await("saved server directory") { AppController.loadingPlaylistId == null && AppController.selectedPlaylistId == "music" }
            ui { AppController.selectPlaylist(id) }
            await("public user playlist") { AppController.selectedPlaylistId == id && AppController.loadingPlaylistId == null }
            val a = ui { player.songs[0] }
            val b = ui { player.songs[1] }
            play(a, "auto", local = false)
            await("stream A cached") { cache.isCached(a) && cache.count == 1 && !cache.writing }
            play(b, "auto", local = false)
            await("stream B cached") { cache.isCached(b) && cache.count == 2 && !cache.writing }
            disconnectFixture()
            ui { player.prev() }
            await("previous stream without any connection") {
                player.currentSong == a && cache.usingLocal && !cache.usingPartial && player.isPlaying && player.positionSec > 0.4
            }
            ui { player.seekTo(32.0) }
            await("previous stream seek") { player.positionSec > 32.5 && player.isPlaying }
        } else {
            ui {
                assertSettingOnMain()
                assertEquals(id, AppController.selectedPlaylistId)
                assertEquals(2, player.songs.size)
                assertEquals(listOf(0, 1), player.songs.map { it.index })
                assertTrue(player.songs.first().fileName.startsWith("01 "))
                assertTrue(player.songs.last().fileName.startsWith("02 "))
                assertTrue(player.songs.all { cache.isCached(it) })
                assertEquals(2, cache.count)
            }
            val b = ui { player.songs[1] }
            play(b, "auto", local = true)
            if (phase == "restart") {
                ui { AppController.selectPlaylist("music") }
                await("directory with no audio downloads") {
                    AppController.selectedPlaylistId == "music" && player.songs.size == 2 &&
                        player.songs.none { cache.isCached(it) }
                }
                ui { AppController.selectPlaylist(id) }
                await("back to user list") { AppController.selectedPlaylistId == id && player.songs.size == 2 }
            }
        }
        ui { player.release(); PlaybackService.stop(instrumentation.targetContext) }
    }

    private fun assertSettingOnMain() {
        assertTrue(cache.enabled)
        assertTrue(Prefs(instrumentation.targetContext).audioCacheEnabled)
    }

    @Test fun clearDuringTransfer() {
        requireFixture()
        val stage = InstrumentationRegistry.getArguments().getString("cacheStage")
        assumeTrue(stage == "slow" || stage == "resize")
        val song = awaitSong()
        val prior = ui { player.streamMode }
        try {
            clearAndCheck(song)
            ui { cache.setEnabled(true) }
            play(song, "original", local = false)
            await("downloading") { cache.writing && cache.bytes > 0 && cache.count == 0 }
            val before = ui { player.positionSec }
            if (stage == "resize") {
                ui { cache.changeLimitMb(1) }
                await("reservation dropped") {
                    !cache.resizing && !cache.writing && cache.bytes == 0L && cache.count == 0
                }
                ui { cache.changeLimitMb(2048) }
                await("limit restored") { !cache.resizing }
            } else clearAndCheck(song)
            await("uninterrupted stream") { player.isPlaying && player.positionSec > before + 1.0 }
            ui { player.seekTo(47.0) }
            await("post-clear range seek") { player.isPlaying && player.positionSec > 47.5 }
            await("no delayed republish", 30_000L) { player.positionSec > 56.5 }
            ui {
                assertFalse(cache.isCached(song))
                assertEquals(0, cache.count)
                assertEquals(0L, cache.bytes)
                assertTrue(instrumentation.targetContext.cacheDir.resolve("played-v1").listFiles().isNullOrEmpty())
            }
        } finally {
            ui {
                player.release()
                player.chooseStreamMode(prior)
                cache.changeLimitMb(2048)
                cache.setEnabled(false)
                PlaybackService.stop(instrumentation.targetContext)
            }
        }
    }

    private fun awaitSong(): Song {
        val fixtureName = "01 测试音 - 午后.mp3"
        await("silent fixture library") {
            !AppController.scanning && !cache.loading && !cache.clearing &&
                player.songs.any { it.fileName == fixtureName && it.compactTags }
        }
        return ui { player.songs.single { it.fileName == fixtureName } }
    }

    @Test fun optInReplayQualityAndLiveClear() {
        requireFixture()
        val song = awaitSong()
        val initialMode = ui { player.streamMode }
        val initialEnabled = ui { cache.enabled }
        try {
            assertSetting(false)
            clearAndCheck(song)
            play(song, "lite", local = false)
            ui {
                assertFalse(cache.writing)
                player.release()
                cache.refresh()
            }
            await("disabled cache inventory") { !cache.loading }
            ui {
                assertEquals(0, cache.count)
                assertEquals(0L, cache.bytes)
                cache.setEnabled(true)
            }
            assertSetting(true)
            cacheOneTrack(song)
            play(song, "lite", local = true)

            // Keep decoding from the open track even after its on-disk entry has been removed.
            val before = ui { player.positionSec }
            clearAndCheck(song)
            await("continued playback after clear") { player.isPlaying && player.positionSec > before + 0.5 }
            ui { player.seekTo(46.0) }
            await("seek into the tail after clear") { player.isPlaying && player.positionSec > 46.5 }
            ui {
                assertEquals(0L, cache.bytes)
                assertFalse(cache.isCached(song))
                player.release()
            }

            cacheOneTrack(song)
            // A cached low-bitrate copy must not satisfy an explicit request for the original.
            play(song, "original", local = false)
            ui {
                player.release()
                cache.setEnabled(false)
            }
            assertSetting(false)
            await("writes stopped") { !cache.loading && !cache.writing }
            val retained = ui { cache.bytes }
            assertTrue("turning off must preserve existing files", retained > 0L)
            play(song, "lite", local = false)
            ui {
                assertFalse(cache.writing)
                assertEquals(retained, cache.bytes)
                player.release()
                cache.setEnabled(true)
            }
            play(song, "lite", local = true)
            ui {
                player.release()
                cache.setEnabled(false)
            }
            clearAndCheck(song)
            assertSetting(false)
        } finally {
            ui {
                player.release()
                player.chooseStreamMode(initialMode)
                cache.setEnabled(initialEnabled)
                if (!cache.clearing && cache.count > 0) cache.clear()
                PlaybackService.stop(instrumentation.targetContext)
            }
        }
    }
}
