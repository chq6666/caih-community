package com.example.myapplication12

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.example.myapplication12.core.AppController as app
import com.example.myapplication12.core.Config
import com.example.myapplication12.media.PlaybackCache as cache
import com.example.myapplication12.media.PlayerController as player
import com.example.myapplication12.media.PlaybackService
import com.example.myapplication12.ui.CaihMusicTheme
import com.example.myapplication12.ui.PlayerScreen
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Three fresh processes on the same test package. Only run with tools/lyrics-fixture.js. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class LyricsPlaybackTest {
    companion object {
        private val stage get() = InstrumentationRegistry.getArguments().getString("lyricStage")
        @BeforeClass @JvmStatic fun enabled() {
            assumeTrue(stage in listOf("primary", "repair", "offline"))
            assumeTrue(BuildConfig.APPLICATION_ID.endsWith(".testplayer") && Config.BASE_URL == "http://127.0.0.1:31415")
        }
    }
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun play(i: Int, local: Boolean, lyric: String? = null) {
        compose.runOnIdle { player.play(i) }
        compose.waitUntil(22000) {
            player.isPlaying && !app.lyricsLoading && player.currentIndex == i && player.positionSec > 0.35
        }
        compose.runOnIdle {
            assertEquals(local, cache.usingLocal)
            if (lyric != null) {
                assertEquals("track $i ${app.lyricMessage}", 20, app.lyrics.size)
                assertTrue(app.lyrics.first().en.contains(lyric))
            }
        }
    }

    @Test fun onlineThenRecoverThenOffline() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                Box(Modifier.requiredSize(360.dp, 760.dp).testTag("lyrics-preview")) {
                    CaihMusicTheme(dark = false) { PlayerScreen() }
                }
            }
        }
        compose.waitUntil(15000) { !app.scanning && app.loadingPlaylistId == null && !cache.loading &&
            player.songs.size == 5 && player.songs[0].name == "00 内嵌歌词" }
        val dir = File(context.cacheDir, "played-v1")
        try {
            if (stage == "primary") {
                compose.runOnIdle { cache.setEnabled(false); cache.clear(); player.chooseStreamMode("lite") }
                compose.waitUntil(5000) { !cache.clearing && cache.count == 0 }
                play(0, false, "同步测试")
                play(1, false, "同步测试")
                compose.runOnIdle { cache.setEnabled(true) }
                play(0, false, "同步测试")
                compose.waitUntil(6000) { cache.count == 1 && dir.listFiles().orEmpty().any { it.extension == "lrc" } }
                compose.runOnIdle { player.release() }
                // Simulate a 2.3 copy with an unreadable tag file and no separate lyric text.
                dir.listFiles().orEmpty().filter { it.extension == "lrc" }.forEach { check(it.delete()) }
                val onlyAudio = dir.listFiles().orEmpty().single { it.extension == "audio" }
                File(dir, onlyAudio.nameWithoutExtension + ".tags").writeText("bad-tag")
                play(2, false, "独立歌词")
                compose.runOnIdle { player.seekTo(15.2) }
                compose.waitUntil(5000) { app.currentLyricLine()?.contains("独立歌词") == true && player.positionSec > 15.2 }
                compose.onNodeWithText("独立歌词 第 6 行").performScrollTo().assertIsDisplayed()
                val image = compose.onNodeWithTag("lyrics-preview", useUnmergedTree = true).captureToImage().asAndroidBitmap()
                File(context.cacheDir, "lyrics-playback.png").outputStream().use {
                    check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                play(3, false)
                compose.onNodeWithText("这是第二行", substring = true).performScrollTo().assertIsDisplayed()
                play(4, false)
                compose.runOnIdle { assertTrue(app.lyrics.isEmpty()); assertNull(app.plainLyrics) }
                compose.onNodeWithText("重新加载").performScrollTo().performClick()
                compose.waitUntil(8000) { !app.lyricsLoading && app.lyricMessage.isNotEmpty() }
                compose.onNodeWithText("联网找词").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithText("搜索").performScrollTo().performClick()
                compose.waitUntil(7000) {
                    compose.onAllNodesWithText("测试候选版本").fetchSemanticsNodes().isNotEmpty()
                }
                compose.runOnIdle { assertTrue(app.lyrics.isEmpty()) }
                // Live lookup is separately opt-in. Only the fixture's fixed numeric track ID is used.
                if (InstrumentationRegistry.getArguments().getString("verifyExternalLyrics") == "true") {
                    compose.onNodeWithText("测试候选版本").performClick()
                    compose.waitUntil(17000) { app.lyrics.size > 3 }
                    compose.onNodeWithText("校准歌词 ▾").performScrollTo().performClick()
                    compose.onNodeWithText("联网找词").performScrollTo().assertIsDisplayed()
                }
            } else {
                compose.runOnIdle { assertTrue(app.offlineQueue) }
                play(0, true, "同步测试")
                play(2, true, "独立歌词")
                play(3, true)
                compose.runOnIdle { assertTrue(app.plainLyrics?.contains("这是第二行") == true) }
                compose.waitUntil(5000) { dir.listFiles().orEmpty().count { it.extension == "lrc" } >= 3 }
                if (InstrumentationRegistry.getArguments().getString("verifyExternalLyrics") == "true") {
                    play(4, true)
                    compose.runOnIdle { assertTrue(app.lyrics.size > 3) }
                }
            }
        } finally {
            compose.runOnIdle {
                player.release()
                if (stage == "offline") { cache.setEnabled(false); cache.clear() }
                PlaybackService.stop(context)
            }
        }
    }
}
