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
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Config
import com.example.myapplication12.media.ListeningEffects
import com.example.myapplication12.media.PlaybackCache
import com.example.myapplication12.media.PlaybackService
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.ui.CaihMusicTheme
import com.example.myapplication12.ui.PlayerScreen
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Opt-in loopback-only captures of the Compose tree. No device display settings are changed. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 26)
class SmallScreenTest {
    companion object {
        @BeforeClass @JvmStatic fun enabled() {
            assumeTrue(InstrumentationRegistry.getArguments().getString("musicScreens") == "loopback")
            assumeTrue(Config.BASE_URL.isEmpty() || (BuildConfig.APPLICATION_ID.endsWith(".testplayer") &&
                Config.BASE_URL == "http://127.0.0.1:31415"))
        }
    }
    @get:Rule val compose = createComposeRule()
    private fun save(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        val node = if (dialog) compose.onNode(isDialog()) else compose.onNodeWithTag("preview", useUnmergedTree = true)
        val image = node.captureToImage().asAndroidBitmap()
        val destination = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, name + ".png")
        destination.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun settingsAndListeningOnCompactScreen() {
        val blank = Config.BASE_URL.isEmpty()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                Box(Modifier.requiredSize(360.dp, 740.dp).testTag("preview")) {
                    CaihMusicTheme(dark = false) { PlayerScreen() }
                }
            }
        }
        if (blank) {
            compose.onNodeWithText("保存并进入").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("恢复默认").assertDoesNotExist()
            save("self-host")
            return
        }
        compose.waitUntil(12000) { !AppController.scanning &&
            compose.onAllNodesWithText("01 测试音", substring = true).fetchSemanticsNodes().isNotEmpty() }
        save("compact-player")
        compose.onNodeWithText("播放设置").performScrollTo().performClick()
        val toggle = compose.onNodeWithText("本地缓存")
        val limit = compose.onNodeWithText("缓存上限")
        limit.performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText("设置缓存上限").assertIsDisplayed()
        val field = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        field.assertTextEquals("2048")
        save("cache-limit", dialog = true)
        compose.onNodeWithText("8 GB").performScrollTo().performClick()
        field.assertTextEquals("8192")
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { check(PlaybackCache.limitMb == 2048) }
        limit.performScrollTo().performClick()
        field.performTextReplacement("0")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        field.performTextReplacement("1536")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()
        compose.waitUntil(5000) { !PlaybackCache.resizing && PlaybackCache.limitMb == 1536 }
        compose.onNodeWithText("1536 MB").assertExists()
        limit.performScrollTo().performClick()
        compose.onNodeWithText("2 GB").performScrollTo().performClick()
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(5000) { !PlaybackCache.resizing && PlaybackCache.limitMb == 2048 }
        toggle.performScrollTo().assertIsOff().performClick()
        try {
            toggle.assertIsOn()
            compose.onNodeWithText("清除缓存").performScrollTo().assertIsDisplayed()
            if (InstrumentationRegistry.getArguments().getString("cacheUi") == "silent") {
                try {
                    compose.runOnIdle { PlayerController.play(0) }
                    compose.waitUntil(20000) { PlaybackCache.count == 1 && !PlaybackCache.writing }
                    compose.runOnIdle { PlayerController.play(0) }
                    compose.waitUntil(15000) { PlaybackCache.usingLocal && PlayerController.isPlaying }
                    val clear = compose.onNodeWithText("清除缓存")
                    clear.performScrollTo().assertIsEnabled()
                    save("cache-settings")
                    clear.performClick()
                    compose.onNodeWithText("清除本地缓存？").assertIsDisplayed()
                    compose.onNodeWithText("取消").performClick()
                    clear.assertIsEnabled().performClick()
                    compose.onNodeWithText("确认清除").performClick()
                    compose.waitUntil(5000) { !PlaybackCache.clearing && PlaybackCache.bytes == 0L }
                    clear.assertIsNotEnabled()
                    compose.runOnIdle { check(PlayerController.isPlaying) }
                } finally {
                    compose.runOnIdle {
                        PlayerController.release()
                        PlaybackService.stop(InstrumentationRegistry.getInstrumentation().targetContext)
                        if (PlaybackCache.count != 0) PlaybackCache.clear()
                    }
                }
            } else save("cache-settings")
        } finally {
            toggle.performScrollTo().performClick().assertIsOff()
        }
        compose.onNodeWithText("更换服务器").performScrollTo().performClick()
        compose.onNodeWithText("测试连接").performScrollTo().performClick()
        compose.waitUntil(11000) {
            compose.onAllNodesWithText("共享上限",substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("当前使用默认服务器").assertExists()
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithText("音效").performScrollTo().performClick()
        val prior = ListeningEffects.mode
        try {
            compose.onAllNodesWithText("贴耳人声").onFirst().performClick()
            compose.onNodeWithText("对照原声").performClick()
            compose.onNodeWithText("恢复音效").performClick()
            compose.onNodeWithText("重置风格").performScrollTo().assertIsDisplayed()
        } finally {
            compose.runOnIdle { ListeningEffects.choose(prior) }
        }
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithText("在线添加").performScrollTo().performClick()
        compose.waitUntil(11000) {
            compose.onAllNodesWithText("云端测试曲库").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("云端测试曲库").performClick()
        compose.onNodeWithText("备用测试源").performClick()
        compose.onNodeWithText("备用测试源").assertIsDisplayed()
        compose.onNodeWithText("备用测试源").performClick()
        compose.onNodeWithText("云端测试曲库").performClick()
        compose.onNodeWithContentDescription("关闭").performClick()
    }
}
