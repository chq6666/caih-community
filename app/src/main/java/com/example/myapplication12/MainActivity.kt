package com.example.myapplication12

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Diag
import com.example.myapplication12.media.PlaybackService
import com.example.myapplication12.media.PlayerController
import com.example.myapplication12.ui.CaihMusicTheme
import com.example.myapplication12.ui.PlayerScreen

class MainActivity : ComponentActivity() {

    private var askedAboutNotifications = false

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        AppController.init(applicationContext)
        Diag.log("ACT", "onCreate savedInstanceState=${savedInstanceState != null}")

        setContent {
            val dark = AppController.darkMode
            val view = LocalView.current
            if (!view.isInEditMode) {
                // 状态栏/导航栏图标跟着 APP 自己的深色模式走
                LaunchedEffect(dark) {
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !dark
                    controller.isAppearanceLightNavigationBars = !dark
                }
            }
            CaihMusicTheme(dark = dark) {
                val address = AppController.serverAddress
                val playing = PlayerController.isPlaying
                LaunchedEffect(playing) {
                    if (playing && !askedAboutNotifications) {
                        askedAboutNotifications = true
                        requestNotificationPermissionIfNeeded()
                    }
                }
                androidx.compose.runtime.key(address) { PlayerScreen() }
            }
        }

        // 分享链接 / 邀请链接 → ?p=&s=&t=&r=&room=
        if (savedInstanceState == null) {
            AppController.parseDeepLink(intent?.data)?.let { AppController.handleDeepLink(it) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AppController.parseDeepLink(intent.data)?.let { AppController.handleDeepLink(it) }
    }

    /**
     * 每次回到前台都确认一次前台服务还活着。
     * 国产 ROM 有时会把后台服务连同通知一起清掉，这时回来重新 startForegroundService 即可续上，
     * 播放状态本来就在进程里（没被杀的情况下），所以不会打断播放。
     * 只对“正在播放”的情况补挂，避免用户主动划掉通知后又冒出来。
     */
    override fun onStart() {
        super.onStart()
        Diag.log(
            "ACT",
            "onStart playing=${PlayerController.isPlaying} prepared=${PlayerController.isPrepared} " +
                "song='${PlayerController.currentSong?.name}'",
        )
        if (PlayerController.currentSong != null && PlayerController.isPlaying) {
            PlaybackService.ensure(this)
        }
    }

    override fun onStop() {
        Diag.log("ACT", "onStop playing=${PlayerController.isPlaying}")
        super.onStop()
    }

    override fun onDestroy() {
        Diag.log("ACT", "onDestroy isFinishing=$isFinishing")
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
