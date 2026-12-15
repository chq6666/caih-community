package com.example.myapplication12.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.example.myapplication12.MainActivity
import com.example.myapplication12.R
import com.example.myapplication12.core.AppController
import com.example.myapplication12.core.Diag
import com.example.myapplication12.core.MainThread

/**
 * 前台播放服务：系统的音频控制器（通知栏 / 锁屏 / 蓝牙耳机 / 车机）。
 *
 * 与网页的 navigator.mediaSession 对应，但 Android 上它还多一个关键职责：
 * **保活**。只有真正进入前台（startForeground + 可见通知）的进程才不会被系统/国产 ROM
 * 在后台随手回收，所以：
 *   · 只要有歌被加载（不只是正在播放）就让服务处于前台状态；
 *   · 通知里显示封面 + 当前歌词 + 播放控制；
 *   · 回到前台时 MainActivity 会再 ensure 一次，防止服务被系统清掉；
 *   · START_STICKY，被系统重启后若已无播放内容就自行结束。
 */
class PlaybackService : Service() {

    private var session: MediaSession? = null
    private var lastName: String? = null
    private var lastLyric: String? = null
    private var lastPlaying: Boolean? = null

    /** 只有真正进了前台才允许 notify，避免出现“没有前台状态的通知” */
    @Volatile
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        Diag.log("SERVICE", "onCreate")

        session = MediaSession(this, "caih_music").apply {
            setCallback(object : MediaSession.Callback() {
                // 锁屏 / 耳机线控 / 蓝牙车机上的操作也算“用户自己动手了”：
                // 必须先停掉“跟随一起听”，否则几秒后那条跟随重试会把用户刚做的事覆盖掉。
                override fun onPlay() = userAction { PlayerController.resume("media-session") }
                override fun onPause() = userAction { PlayerController.pause("media-session") }
                override fun onStop() = userAction {
                    PlayerController.pause("media-session-stop")
                    stopSelf()
                }

                override fun onSkipToNext() = userAction { PlayerController.next("media-session") }
                override fun onSkipToPrevious() = userAction { PlayerController.prev("media-session") }
                override fun onSeekTo(pos: Long) = userAction { PlayerController.seekTo(pos / 1000.0) }
            })
            isActive = true
        }

        // 传输状态变化 → 刷通知；进度每秒一次 → 只更新歌词行
        PlayerController.onAnyStateChange = {
            MainThread.post { updateNotification() }
        }
        PlayerController.onProgressTick = {
            MainThread.post { updateNotification(progressOnly = true) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Diag.log("SERVICE", "onStartCommand action=${intent?.action ?: "none"}")
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> userAction { PlayerController.togglePlay() }
            ACTION_NEXT -> userAction { PlayerController.next("notification") }
            ACTION_PREV -> userAction { PlayerController.prev("notification") }
            ACTION_STOP -> {
                userAction { PlayerController.pause("notification-stop") }
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // 必须在 5 秒内进入前台；失败就体面退出，避免进程被杀而不是崩溃
        if (!goForeground()) {
            Diag.log("SERVICE", "startForeground 失败")
            AppController.toast("系统拒绝了后台播放服务：请检查通知权限/后台限制，否则锁屏后可能被清理")
            stopSelf()
            return START_NOT_STICKY
        }
        updateNotification()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Diag.log("SERVICE", "onDestroy")
        foregroundStarted = false
        if (PlayerController.onAnyStateChange != null) PlayerController.onAnyStateChange = null
        if (PlayerController.onProgressTick != null) PlayerController.onProgressTick = null
        session?.release()
        session = null
        instance = null
        // 服务结束就把通知收掉（否则已经排队的那次 notify 会留下一个“僵尸通知”）
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 前台

    private fun goForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            },
        )
        foregroundStarted = true
        true
    } catch (_: Throwable) {
        foregroundStarted = false
        false
    }

    private fun updateNotification(progressOnly: Boolean = false) {
        if (!foregroundStarted) return
        // 进度回调只关心“歌词行变了没”，避免每秒重发通知
        val lyric = AppController.currentLyricLine()
        if (progressOnly) {
            if (lyric == lastLyric) return
            lastLyric = lyric
        }
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Throwable) {
        }
        updateSession()
    }

    private fun updateSession() {
        val song = PlayerController.currentSong
        val cover: Bitmap? = AppController.coverBitmap
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song?.name ?: "音乐播放器")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, PlayerController.playlistLabel)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "caih 音乐播放器")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, (PlayerController.durationSec * 1000).toLong())
        if (cover != null) {
            // 锁屏 / 车机 / 蓝牙设备都能看到封面
            metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover)
            metadata.putBitmap(MediaMetadata.METADATA_KEY_ART, cover)
        }
        session?.setMetadata(metadata.build())
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
                        PlaybackState.ACTION_STOP,
                )
                .setState(
                    when {
                        PlayerController.isPlaying -> PlaybackState.STATE_PLAYING
                        PlayerController.canPause -> PlaybackState.STATE_BUFFERING
                        else -> PlaybackState.STATE_PAUSED
                    },
                    (PlayerController.positionSec * 1000).toLong(),
                    PlayerController.rate,
                )
                .build(),
        )
    }

    private fun buildNotification(): Notification {
        val song = PlayerController.currentSong
        val title = song?.name ?: "音乐播放器"
        val lyric = AppController.currentLyricLine()
        lastName = title
        lastLyric = lyric
        lastPlaying = PlayerController.isPlaying

        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle(title)
            // 没有歌词的歌曲显示占位文案；歌词同步刷新
            .setContentText(lyric ?: "暂无歌词")
            .setSubText(PlayerController.playlistLabel.ifBlank { "caih 音乐播放器" })
            .setContentIntent(contentIntent)
            .setOngoing(PlayerController.isPlaying)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        // 注意：这里刻意**不设** setDeleteIntent 为“停止播放”。
        // 某些 ROM 在息屏/清理通知时会触发 delete intent，
        // 那会导致“什么都没干，音乐自己停了”。划掉通知只是收起通知。

        // 封面（没有封面时用占位图，不留空白）
        val cover = AppController.coverBitmap ?: CoverArt.placeholderBitmap(this)
        builder.setLargeIcon(cover)

        builder.addAction(
            Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_transport_previous),
                "上一曲", servicePendingIntent(ACTION_PREV, 1)).build(),
        )
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(this, if (PlayerController.canPause) R.drawable.ic_transport_pause else R.drawable.ic_transport_play),
                if (PlayerController.canPause) "暂停" else "播放",
                servicePendingIntent(ACTION_PLAY_PAUSE, 2),
            ).build(),
        )
        builder.addAction(
            Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_transport_next),
                "下一曲", servicePendingIntent(ACTION_NEXT, 3)).build(),
        )

        builder.setStyle(
            Notification.MediaStyle()
                .setMediaSession(session?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2),
        )
        return builder.build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** 用户在系统音频控制器上的操作：先停止“跟随一起听”，再执行操作本身 */
    private fun userAction(block: () -> Unit) {
        block()
        AppController.onUserTransportAction()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "播放控制",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示当前歌曲封面与歌词，并提供播放控制"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "caih_playback"
        private const val NOTIFICATION_ID = 31415
        const val ACTION_PLAY_PAUSE = "com.example.myapplication12.PLAY_PAUSE"
        const val ACTION_NEXT = "com.example.myapplication12.NEXT"
        const val ACTION_PREV = "com.example.myapplication12.PREV"
        const val ACTION_STOP = "com.example.myapplication12.STOP"

        @Volatile
        private var instance: PlaybackService? = null

        /** 一加载歌曲就调用：让服务进入前台，进程才不会被后台清理 */
        fun ensure(context: Context) {
            try {
                context.startForegroundServiceCompat()
            } catch (_: Throwable) {
                try {
                    @Suppress("DEPRECATION")
                    context.startService(Intent(context, PlaybackService::class.java))
                } catch (_: Throwable) {
                }
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, PlaybackService::class.java))
            } catch (_: Throwable) {
            }
        }

        private fun Context.startForegroundServiceCompat() {
            val intent = Intent(this, PlaybackService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }
    }
}
