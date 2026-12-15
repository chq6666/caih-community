package com.example.myapplication12.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.example.myapplication12.core.Diag
import com.example.myapplication12.core.ErrorVerdict
import com.example.myapplication12.core.MainThread
import com.example.myapplication12.core.PlayerErrorPolicy
import com.example.myapplication12.core.RestartBudget
import com.example.myapplication12.core.ShuffleOrder
import com.example.myapplication12.core.Song
import com.example.myapplication12.core.StreamWarmup
import com.example.myapplication12.core.Worker
import com.example.myapplication12.net.Http

/**
 * 播放内核：网页里 Howler 的 Android 对应实现。
 *
 * · 传输控制（播放/暂停/上下曲/随机/单曲循环/跳进度）→ android.media.MediaPlayer
 * · 倍速（0.5x ~ 2x）→ PlaybackParams，speed 与 pitch 取同一个值，与网页 playbackRate 等价
 * · 听音处理只绑定当前播放器的会话。
 * · 音频焦点：瞬时丢失（电话/导航）暂停后自动续播；持久丢失保持暂停
 *
 * 针对“后台/锁屏回来后音乐停止”的加固（`Diag` 会记录每一次 pause 的来源）：
 * · **卡死自愈**：正在播放但进度 12 秒没动（典型的锁屏后网络停摆）→ 原地重连并续播；
 * · **错误自动重试**：MediaPlayer 报错先原地重连 2 次，仍然失败才停下并提示，不再默默停住；
 * · **Wi-Fi 高性能锁**：播放期间持有，避免息屏后 Wi-Fi 省电导致流断；
 * · **代次守卫**：旧播放器释放途中的回调不会污染新歌状态（修“切歌误报 -38”）。
 */
object PlayerController {

    interface Listener {
        fun onSongChanged(index: Int, song: Song)
        fun onPlayStateChanged(playing: Boolean)
        fun onError(message: String)
    }

    private const val TICK_MS = 250L
    private const val FOCUS_GRACE_MS = 10_000L

    /** 传输操作来源标记：一起听的远端跟随（失败时保留播放意图，交给收敛重试继续补） */
    const val REASON_REMOTE = "remote"

    /** 正在播放但进度超过这么久没变化 → 认定为卡死并原地重连 */
    private const val STALL_TIMEOUT_MS = 12_000L

    /** 处于 buffering 状态时的卡死判定阈值（给它更多时间 normal 缓冲） */
    private const val STALL_TIMEOUT_BUFFERING_MS = 30_000L

    /** prepareAsync 超过这么久还没回调 → 认定卡死并重连（息屏缓冲停摆的典型表现） */
    private const val PREPARE_TIMEOUT_MS = 25_000L

    /**
     * 一次“稳定播放会话”内允许的原地重连总次数（错误重试 / 卡死自愈 / prepare 超时 **共用**这一个预算）。
     *
     * 为什么必须共用、而且不能一成功就清零：
     * 现场日志里同一首歌反复 `prepared+started` + 反复 `MediaPlayer 错误 what=-38 第1次` ——
     * 因为原来 `onPrepared` 会把计数清零，“最多重试 2 次”的闸门永远触发不了，
     * 于是“报错 → 重连 → 就绪 → 又报错”可以无限循环；每次重连还会把进度清 0，
     * 界面看起来就是“一直跳回最开始播放，再暂停，再跳回去”。
     */
    private const val MAX_RESTARTS = 3

    /** 真正稳定播放这么久，才恢复重连预算（把“成功一次”和“稳定播放”区分开） */
    private const val STABLE_PLAY_MS = 15_000L

    /** 报错后先观察这么久，确认播放器没有自行恢复，才真的重连 */
    private const val ERROR_VERIFY_MS = 1200L

    /** 报错时还在 prepare：再等这么久（假警报基本都在这个窗口里自愈） */
    private const val ERROR_VERIFY_SLOW_MS = 4000L

    /** 报错后原地重连前的等待（给流一点喘息时间，避免立刻又撞上同一个错误） */
    private const val RETRY_DELAY_MS = 900L

    // ---------------- 可观察状态（Compose） ----------------
    var songs by mutableStateOf<List<Song>>(emptyList())
        private set

    var currentIndex by mutableStateOf(0)
        private set

    var currentSong by mutableStateOf<Song?>(null)
        private set

    var isPlaying by mutableStateOf(false)
        private set

    var isPrepared by mutableStateOf(false)
        private set

    /** 是否有一个活着的播放器实例（加载中/已就绪/已暂停都算；空闲时为 false） */
    val hasPlayer: Boolean get() = player != null

    /**
     * “应该正在播放”的播放意图 —— **一起听广播出去的就是它，不是 [isPlaying]**。
     *
     * 区别：isPlaying 是解码器**此刻**的真实状态，切歌、prepare、缓冲期间都是 false；
     * 而一起听的对端拿到 playing=false 会当成“对端按了暂停”直接 pause（网页端 applyRemoteState 就是这样）。
     * 之前切歌后 600ms 推出去的正是这个 false，于是对端被按停 —— 一起听的“切歌不同步”有一半来自这里。
     * 所以：请求播放的那一刻就置 true，只有真正的暂停（用户/通知栏/耳机）、
     * 放不出来而放弃、释放播放器才回到 false。
     */
    var playIntent by mutableStateOf(false)
        private set

    var positionSec by mutableStateOf(0.0)
        private set

    var durationSec by mutableStateOf(0.0)
        private set

    var rate by mutableStateOf(1.0f)
        private set

    var isShuffle by mutableStateOf(false)
        private set

    var isLoop by mutableStateOf(false)
        private set

    var lastError by mutableStateOf<String?>(null)
        private set

    /** 当前歌单的显示名（通知栏副标题用） */
    var playlistLabel by mutableStateOf("")

    var listener: Listener? = null

    /** 状态变化回调：通知栏/MediaSession 用它刷新 */
    var onAnyStateChange: (() -> Unit)? = null

    /** 进度变化回调：每秒最多一次（通知栏歌词行用） */
    var onProgressTick: ((Double) -> Unit)? = null

    private var appContext: Context? = null
    private var player: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * 随机播放的洗牌序列（见 [ShuffleOrder]）。
     * 一轮之内每首歌恰好一次、绝不短期回跳 —— 修“随机播放感觉不随机”。
     */
    private val shuffleOrder = ShuffleOrder()

    /** 播放器代次：只有当前代次的回调才有效 */
    private var generation = 0

    /** 一起听/分享链接要求“切歌并跳到指定进度”：prepare 完成后立刻 seek */
    private var pendingSeekSec: Double? = null

    /**
     * 这一次加载完成后是否要自动开始播放。
     *
     * 与 [startStreaming] 的 autoplay 参数同义，区别是它可以被**中途取消**：
     * 一起听里“歌还在加载、对端又按了暂停”时，必须把已经排队的自动播放撤掉，
     * 否则歌一加载完就自己响起来，用户在对端按的暂停等于没按。
     */
    private var autoplayAllowed = false

    /** 瞬时失去焦点（打电话等）时记住“恢复后要不要接着放” */
    private var resumeOnFocusGain = false

    /** 焦点宽限截止时间（毫秒时间戳）：超过这个时间才拿回焦点就不续播 */
    private var focusLossGraceUntil = 0L

    // 卡死检测
    private var lastPositionMs = -1
    private var lastAdvanceAt = 0L

    /** 本次会话已经用掉的重连次数（见 [MAX_RESTARTS]）；稳定播放满 [STABLE_PLAY_MS] 后清零 */
    private val restartBudget = RestartBudget(MAX_RESTARTS, STABLE_PLAY_MS)

    // 报错后“先观察再动手”的现场记录（见 onPlayerError）
    private var errorPending = false
    private var errorGen = -1
    private var errorWhat = 0
    private var errorExtra = 0
    private var errorAtPos = 0.0
    private var errorDeferred = false

    var isBuffering by mutableStateOf(false)
        private set
    var streamMode by mutableStateOf("auto")
        private set
    private var preferLiteUntil = 0L
    private var correction = 1f
    private var correctionToken = 0
    var pendingRoomPosition: ((Song) -> Double?)? = null
    var canAutoAdvance: (() -> Boolean)? = null
    var onAutoAdvance: (() -> Unit)? = null
    var onBufferRecovered: (() -> Unit)? = null

    fun chooseStreamMode(mode: String) {
        if (mode !in listOf("original", "auto", "lite")) return
        streamMode = mode
        com.example.myapplication12.core.AppController.prefs.streamMode = mode
        if (mode != "auto") preferLiteUntil = 0L
        com.example.myapplication12.core.AppController.cacheAvailabilityChanged()
    }

    private val warmup = StreamWarmup()

    private fun effectiveMode(context: Context): String {
        val metered = runCatching {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered
        }.getOrDefault(false)
        val wantLite = streamMode == "lite" || (streamMode == "auto" &&
            (metered || android.os.SystemClock.elapsedRealtime() < preferLiteUntil))
        return if (wantLite) "lite" else streamMode
    }

    private fun warmStream(song: Song) {
        if (com.example.myapplication12.core.AppController.offlineQueue) return
        if (!song.compactTags || streamMode == "original" || canAutoAdvance?.invoke() == false) return
        val mode = effectiveMode(appContext ?: return)
        if (PlaybackCache.hasCopy(song, mode)) return
        if (!warmup.reserve(song.url, mode, SystemClock.elapsedRealtime())) return
        val url = song.streamUrl(mode, java.util.UUID.randomUUID().toString())
        Worker.run { Http.warmStream(url) }
    }

    private fun prepareNext() {
        if (!isPlaying || isBuffering || isLoop || songs.size < 2 ||
            !warmup.nearEnd(positionSec, durationSec, rate)) return
        val next = if (isShuffle) shuffleOrder.peekNext() ?: return else (currentIndex + 1) % songs.size
        songs.getOrNull(next)?.let(::warmStream)
    }

    fun correctDrift(factor: Float) {
        val token = ++correctionToken
        val next = if (isPlaying && isPrepared && !isBuffering) factor.coerceIn(0.975f, 1.025f) else 1f
        if (next != correction) {
            correction = next
            if (isPlaying && isPrepared) applyRate()
        }
        if (next != 1f) MainThread.postDelayed(6500) {
            if (token == correctionToken) correctDrift(1f)
        }
    }

    /** 当前是否持有音频焦点（切歌时不再 abandon/request 反复折腾音频通路） */
    private var hasAudioFocus = false

    // 电源锁：播放/缓冲期间保持 CPU 与 Wi-Fi 清醒，避免息屏后流断
    private var cpuLock: PowerManager.WakeLock? = null
    private const val CPU_LEASE_MS = 10 * 60 * 1000L
    private var renewAt = Long.MAX_VALUE

    private var lastProgressEmitSec = 0L

    private val progressTick = Runnable { tick() }

    /** 进度轮询（网页里是 requestAnimationFrame(updateProgressBar)） */
    private fun tick() {
        val mp = player ?: return
        try {
            val posMs = mp.currentPosition
            positionSec = posMs / 1000.0
            val d = mp.duration
            if (d > 0) durationSec = d / 1000.0

            if (isPlaying) {
                if (SystemClock.elapsedRealtime() >= renewAt) {
                    renewAt = SystemClock.elapsedRealtime() + CPU_LEASE_MS / 2
                    runCatching { cpuLock?.acquire(CPU_LEASE_MS) }
                }
                if (posMs != lastPositionMs) {
                    lastPositionMs = posMs
                    lastAdvanceAt = System.currentTimeMillis()
                    // 报错后进度很快就往前走了 → 那个错误是假警报，立刻撤掉观察（不必等到 1.2s）
                    if (errorPending && positionSec > errorAtPos + 0.5) {
                        errorPending = false
                        Diag.log(
                            "PLAYER",
                            "错误是假警报：进度已恢复推进（pos=${"%.1f".format(positionSec)}），继续播放",
                        )
                    }
                } else if (lastAdvanceAt > 0) {
                    // 缓冲中给更长的宽限（慢网正常缓冲），完全不动就按卡死处理
                    val limit = if (isBuffering) STALL_TIMEOUT_BUFFERING_MS else STALL_TIMEOUT_MS
                    if (System.currentTimeMillis() - lastAdvanceAt > limit) {
                        recoverFromStall(limit)
                    }
                }
            } else {
                lastPositionMs = posMs
                lastAdvanceAt = System.currentTimeMillis()
            }
        } catch (_: Throwable) {
        }

        val now = System.currentTimeMillis()
        // 稳定播放满 STABLE_PLAY_MS 才恢复重连预算：
        // 只看“onPrepared 成功”是不够的 —— 恰好会导致“报错→重连→就绪→再报错”的无限循环。
        if (isPlaying && restartBudget.onProgress(now)) {
            Diag.log("PLAYER", "已稳定播放 ${STABLE_PLAY_MS / 1000}s，恢复重连预算")
        }
        if (now - lastProgressEmitSec >= 1000) {
            lastProgressEmitSec = now
            ListeningEffects.onPlaybackTick()
            prepareNext()
            onProgressTick?.invoke(positionSec)
        }
        if (isPlaying) MainThread.postDelayed(progressTick, TICK_MS)
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val label = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
            AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "CAN_DUCK"
            else -> "other($change)"
        }
        Diag.log("FOCUS", "$label isPlaying=$isPlaying resumePending=$resumeOnFocusGain")
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                // 永久丢失正常情况下不续播；但有些 ROM 处理锁屏提示音时会短暂发 LOSS，
                // 所以给 10 秒宽限——宽限内拿回焦点就接着放。
                hasAudioFocus = false
                resumeOnFocusGain = isPlaying
                focusLossGraceUntil = System.currentTimeMillis() + FOCUS_GRACE_MS
                pauseInternal("focus-loss($label)")
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                player?.setVolume(0.2f, 0.2f)
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                player?.setVolume(1f, 1f)
                if (resumeOnFocusGain && System.currentTimeMillis() <= focusLossGraceUntil) {
                    resumeOnFocusGain = false
                    resume("focus-gain")
                }
            }
        }
    }

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            ListeningEffects.init(context.applicationContext)
            streamMode = com.example.myapplication12.core.AppController.prefs.streamMode
            PlaybackCache.init(context.applicationContext)
            audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }
    }

    private fun trackKey(song: Song): String {
        val base = com.example.myapplication12.core.Config.BASE_URL
        return if (base == com.example.myapplication12.core.Config.defaultServer) song.src else base + song.src
    }

    fun setPlaylist(list: List<Song>, retainedIndex: Int = -1, initialIndex: Int = 0) {
        if (retainedIndex in list.indices) {
            if (songs != list) shuffleOrder.reset()
            songs = list
            currentIndex = retainedIndex
            currentSong = list[retainedIndex]
            onAnyStateChange?.invoke()
            return
        }
        // 切歌单必须先停掉旧播放：否则旧歌继续出声、tick() 把旧进度刷在新歌单名字下，
        // 用户此时按“播放/暂停”也会先作用到旧歌上。
        // generation 先自增：旧代次的 onPrepared/错误回调/prepare 看门狗全部立即失效，
        // 避免停完之后旧看门狗醒来又把“新歌单的第一首”无端起播。
        if (player != null || playIntent) {
            generation++
            pauseInternal("setPlaylist")
            releasePlayer()
            errorPending = false
        }
        lastError = null
        songs = list
        currentIndex = initialIndex.takeIf { it in list.indices } ?: 0
        pendingSeekSec = null
        resumeOnFocusGain = false
        currentSong = list.getOrNull(currentIndex)
        // Only warm the visible selection after browsing has settled.
        val selected = currentSong
        if (selected != null) MainThread.postDelayed(1600) {
            if (currentSong === selected && player == null && !playIntent) warmStream(selected)
        }
        ListeningEffects.selectTrack(currentSong?.let { trackKey(it) })
        shuffleOrder.reset()
        positionSec = 0.0
        durationSec = 0.0
        isPrepared = false
        onAnyStateChange?.invoke()
    }

    fun songAt(index: Int): Song? = songs.getOrNull(index)

    // ------------------------------------------------------------------ 传输

    fun play(index: Int, autoplay: Boolean = true, reason: String = "user") =
        playAt(index, 0.0, autoplay, reason)

    fun playAt(index: Int, timeSec: Double, autoplay: Boolean, reason: String = "user") {
        val song = songs.getOrNull(index) ?: return
        val app = com.example.myapplication12.core.AppController
        if (app.offlineLibrary && !app.scanning && !PlaybackCache.canReplay(song) && reason != REASON_REMOTE) {
            app.toast("这首歌还没有本地音频，请联网后重新扫描歌单")
            return
        }
        if (PlaybackCache.enabled && !PlaybackCache.hasLibrary && !app.offlineQueue) app.keepCurrentLibrary()
        pendingSeekSec = timeSec.takeIf { it.isFinite() && it > 0.05 }
        Diag.log("PLAYER", "play #$index '${song.name}' autoplay=$autoplay reason=$reason")
        // 用户/上层显式要求播这一首：重连预算重新给足，之前的报错观察作废
        restartBudget.reset()
        errorPending = false
        currentIndex = index
        currentSong = song
        lastError = null
        // 开着随机时让洗牌序列对准新歌（歌单换过就按当前歌重新洗一条）
        if (isShuffle) {
            if (shuffleOrder.isReadyFor(songs.size)) {
                shuffleOrder.syncTo(index)
            } else {
                shuffleOrder.rebuild(songs.size, index, anchorFirst = false)
            }
        }
        startStreaming(song, autoplay)
        listener?.onSongChanged(index, song)
        onAnyStateChange?.invoke()
    }

    val canPause: Boolean get() = isPlaying || (playIntent && !isPrepared)

    fun togglePlay() {
        if (canPause) pause("toggle") else resume("toggle")
    }

    fun pause(reason: String = "user") {
        // 用户（或通知栏/耳机）主动暂停：不再因为焦点恢复而自动续播
        resumeOnFocusGain = false
        pauseInternal(reason)
    }

    private fun pauseInternal(reason: String) {
        val mp = player
        val wasPlaying = isPlaying || playIntent
        correction = 1f
        correctionToken++
        if (mp != null) {
            try {
                if (isPrepared && mp.isPlaying) mp.pause()
            } catch (_: Throwable) {
            }
        }
        isPlaying = false
        restartBudget.onPlayStopped()
        // 暂停是明确的“不想放了” → 播放意图收回，广播给一起听的对端就是 playing=false
        playIntent = false
        // preparing 期间的暂停同样要撤掉“就绪即自动起播”的许可：
        // 否则弱网点歌 → 通知栏按暂停 → onPrepared 只看 autoplayAllowed 就 start()，
        // 结果“暂停之后自己响起来”。与 cancelPendingAutoplay() 的语义保持一致。
        autoplayAllowed = false
        MainThread.remove(progressTick)
        releaseWifiLock()
        // 暂停时把焦点还回去（做好邻居）。注意**切歌不再放弃焦点** —— 见 releasePlayer() 的注释：
        // 每首歌 abandon→request 一次会把音频通路反复拆建，现场 -38 很可能就是这么来的。
        abandonFocus()
        if (wasPlaying) {
            Diag.log("PLAYER", "pause reason=$reason pos=${"%.1f".format(positionSec)}")
            listener?.onPlayStateChanged(false)
            onAnyStateChange?.invoke()
        }
    }

    fun resume(reason: String = "user") {
        val mp = player
        if (mp == null) {
            if (songs.isNotEmpty()) playAt(currentIndex, positionSec, autoplay = true, reason = reason)
            return
        }
        if (!isPrepared) {
            // preparing 窗口内的“播放”：此时 mp.start() 尚不合法（-38 异常被吞、
            // 意图还会被误收回，最终只能靠 pendingAutoplay 兜底）。
            // 这里只表达意图并重新放行 onPrepared 的自动起播（焦点由 onPrepared 统一申请）；
            // prepare 真卡死仍有看门狗兜底 —— 意图恢复后它照常按预算重连。
            playIntent = true
            autoplayAllowed = true
            Diag.log("PLAYER", "resume reason=$reason 但未就绪：记播放意图，等待 onPrepared 起播")
            onAnyStateChange?.invoke()
            return
        }
        // 已经表达了“要放”的意图；即使这次没能放起来，一起听的收敛重试也会按这个意图接着补
        playIntent = true
        if (!requestFocus()) {
            Diag.log("PLAYER", "resume reason=$reason 但没拿到音频焦点（意图=$playIntent）")
            // 用户自己点的播放：失败就收回意图，免得界面/房间状态说“在播”而实际没声音；
            // 一起听跟随（reason=remote）保留意图，交给收敛重试继续补。
            if (reason != REASON_REMOTE) playIntent = false
            return
        }
        try {
            mp.start()
            applyRate()
            acquireWifiLock()
            isPlaying = true
            PlaybackCache.started()
            restartBudget.onPlayStarted(System.currentTimeMillis())
            lastPositionMs = -1
            lastAdvanceAt = System.currentTimeMillis()
            MainThread.remove(progressTick)
            MainThread.postDelayed(progressTick, TICK_MS)
            Diag.log("PLAYER", "resume reason=$reason")
            listener?.onPlayStateChanged(true)
            onAnyStateChange?.invoke()
        } catch (t: Throwable) {
            Diag.log("PLAYER", "resume 失败: ${t.message}")
            if (reason != REASON_REMOTE) playIntent = false
        }
    }

    /**
     * 下一曲。
     *
     * · 随机关闭：在播放列表里**按顺序**切下一首（末尾绕回开头）——
     *   不再与播放历史扯上关系；
     * · 随机开启：沿洗牌序列前进，一轮之内不重复（修“随机播放感觉不随机”）。
     */
    fun next(reason: String = "user") {
        if (songs.isEmpty()) return
        val ni = if (isShuffle) {
            if (!shuffleOrder.isReadyFor(songs.size)) {
                shuffleOrder.rebuild(songs.size, currentIndex, anchorFirst = false)
            }
            shuffleOrder.nextAfter(currentIndex)
        } else {
            (currentIndex + 1) % songs.size
        }
        play(availableIndex(ni, 1), autoplay = true, reason = "next($reason)")
    }

    /**
     * 上一曲。
     *
     * · 随机关闭：在播放列表里**按顺序**切上一首（开头绕回末尾），首尾相接 ——
     *   原来走播放历史栈，用户感知就是“上一曲切到的不是列表里的上一首”；
     * · 随机开启：沿洗牌序列原路回退（退回刚放过的那首）。
     */
    fun prev(reason: String = "user") {
        if (songs.isEmpty()) return
        val pi = if (isShuffle) {
            if (!shuffleOrder.isReadyFor(songs.size)) {
                shuffleOrder.rebuild(songs.size, currentIndex, anchorFirst = false)
            }
            shuffleOrder.prevFrom()
        } else {
            (currentIndex - 1 + songs.size) % songs.size
        }
        play(availableIndex(pi, -1), autoplay = true, reason = "prev($reason)")
    }

    /** Keep the full playlist order for display and sync. Skip unavailable audio during offline transport. */
    private fun availableIndex(start: Int, direction: Int): Int {
        if (!com.example.myapplication12.core.AppController.offlineLibrary) return start
        var index = start
        repeat(songs.size) {
            if (PlaybackCache.canReplay(songs[index])) return index
            index = (index + direction + songs.size) % songs.size
        }
        return start
    }

    fun seekTo(seconds: Double) {
        val mp = player ?: return
        try {
            val ms = (seconds.coerceAtLeast(0.0) * 1000).toInt()
            mp.seekTo(ms)
            positionSec = seconds.coerceAtLeast(0.0)
            lastPositionMs = ms
            lastAdvanceAt = System.currentTimeMillis()
        } catch (_: Throwable) {
        }
        onAnyStateChange?.invoke()
        onProgressTick?.invoke(positionSec)
    }

    fun updateRate(value: Float) {
        if (!value.isFinite()) return
        correction = 1f
        correctionToken++
        rate = value.coerceIn(0.5f, 2.0f)
        // 在 Prepared 或 Paused 状态设置非零 speed 会让 MediaPlayer 隐式 start()。
        if (isPlaying) applyRate()
        onAnyStateChange?.invoke()
    }

    /**
     * 取消“这次加载完成后自动播放”（一起听：歌还在加载时对端又按了暂停）。
     *
     * 只作用于本次 prepare 的 autoplay 判断；焦点、错误重试等其它逻辑一律不动。
     * 下一次 [play] 会重新置位。
     */
    fun cancelPendingAutoplay(reason: String) {
        if (!autoplayAllowed && !playIntent) return
        autoplayAllowed = false
        playIntent = false
        Diag.log("PLAYER", "取消待自动播放（$reason）")
        onAnyStateChange?.invoke()
    }

    /**
     * 远端又要求播放了：把“本次加载完成后自动播放”重新置位。
     *
     * 没有它就有个死角：歌还在加载时对端按了暂停 → 自动播放被取消 → 对端马上又按播放，
     * 但这次加载的 autoplay 已经取消了 → 歌加载完仍停着，看起来就是“一直暂停”。
     */
    fun allowPendingAutoplay(reason: String) {
        if (autoplayAllowed && playIntent) return
        autoplayAllowed = true
        playIntent = true
        Diag.log("PLAYER", "重新允许自动播放（$reason）")
        onAnyStateChange?.invoke()
    }

    fun toggleShuffle() {
        isShuffle = !isShuffle
        if (isShuffle) {
            // 打开随机：把当前歌放到序列开头，下一首立即换一首没放过的
            shuffleOrder.rebuild(songs.size, currentIndex, anchorFirst = true)
        } else {
            shuffleOrder.reset()
        }
        Diag.log("PLAYER", "随机播放=${if (isShuffle) "开（已洗牌）" else "关"}")
        onAnyStateChange?.invoke()
    }

    fun toggleLoop() {
        isLoop = !isLoop
        onAnyStateChange?.invoke()
    }

    fun release() {
        MainThread.remove(progressTick)
        generation++
        releasePlayer()
        releasePowerLocks()
        abandonFocus()
        isPlaying = false
        isPrepared = false
        playIntent = false
        autoplayAllowed = false
        errorPending = false
        resumeOnFocusGain = false
    }

    // ------------------------------------------------------------------ 内部

    private fun startStreaming(song: Song, autoplay: Boolean, bypassCache: Boolean = false) {
        MainThread.remove(progressTick)
        isPlaying = false
        isPrepared = false
        errorPending = false // 换播放器了：上一次报错的观察作废
        // 请求播放 = 意图；autoplay=false（远端明确暂停时）才收回
        playIntent = autoplay
        autoplayAllowed = autoplay
        positionSec = 0.0
        durationSec = 0.0
        lastPositionMs = -1
        lastAdvanceAt = System.currentTimeMillis()

        releasePlayer()
        correction = 1f
        correctionToken++
        isBuffering = false
        ListeningEffects.selectTrack(trackKey(song))

        val ctx = appContext ?: return
        val gen = ++generation
        // 续播（卡死自愈 / 一起听重拉）时不要把显示进度清成 0：
        // 准备阶段界面会先跳回 0:00、等 prepare 完再跳回去，看起来就是“一直跳回最开始播放”。
        pendingSeekSec?.let { positionSec = it }
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            mp.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK)
            val mode = effectiveMode(ctx)
            val url = song.streamUrl(mode, java.util.UUID.randomUUID().toString())
            Diag.log("PLAYER", "新建播放器 第${gen}代 '${song.name}' autoplay=$autoplay")
            mp.setOnPreparedListener { prepared ->
                if (gen != generation) return@setOnPreparedListener
                isPrepared = true
                try {
                    durationSec = (prepared.duration / 1000.0)
                } catch (_: Throwable) {
                }
                // 注意：这里**不再清零错误计数** —— 一成功就清零正是“报错→重连→就绪→再报错”
                // 无限循环的原因（现场日志里同一首歌反复 prepared+started、每次都是“第1次”）。
                // 现在只有“稳定播放满 STABLE_PLAY_MS”才恢复重连预算（见 tick()）。
                ListeningEffects.attach(prepared)
                // 默认 1.0x 不去碰 PlaybackParams：它会把 AudioTrack 重建一遍，
                // 部分 ROM（现场是 Honor + 蓝牙耳机）上正好把播放搞挂 → -38 → 又重连 → 看起来一直跳。
                pendingRoomPosition?.invoke(song)?.let { pendingSeekSec = it.coerceAtLeast(0.0) }
                pendingSeekSec?.let { target ->
                    val t = if (durationSec > 0) target.coerceAtMost((durationSec - 0.15).coerceAtLeast(0.0)) else target
                    pendingSeekSec = null
                    try {
                        prepared.seekTo((t * 1000).toInt())
                        positionSec = t
                        lastPositionMs = (t * 1000).toInt()
                    } catch (_: Throwable) {
                    }
                }
                if (autoplayAllowed && requestFocus()) {
                    prepared.start()
                    if (rate != 1f) applyRate()
                    acquireWifiLock()
                    isPlaying = true
                    PlaybackCache.started()
                    restartBudget.onPlayStarted(System.currentTimeMillis())
                    lastPositionMs = -1
                    lastAdvanceAt = System.currentTimeMillis()
                    MainThread.remove(progressTick)
                    MainThread.postDelayed(progressTick, TICK_MS)
                    Diag.log("PLAYER", "prepared+started '${song.name}' dur=${"%.1f".format(durationSec)}s effects=${ListeningEffects.mode}")
                    listener?.onPlayStateChanged(true)
                } else {
                    releasePowerLocks()
                    Diag.log(
                        "PLAYER",
                        "prepared '${song.name}' dur=${"%.1f".format(durationSec)}s " +
                            "autoplay=$autoplay 已取消=${!autoplayAllowed}",
                    )
                }
                onAnyStateChange?.invoke()
            }
            mp.setOnCompletionListener {
                if (gen != generation) return@setOnCompletionListener
                Diag.log("PLAYER", "completed '${song.name}' loop=$isLoop")
                isPlaying = false
                if (canAutoAdvance?.invoke() == false) {
                    // The controller picks the next song (including shuffle). Don't race it locally.
                    playIntent = false
                    MainThread.remove(progressTick)
                    releasePowerLocks()
                    onAnyStateChange?.invoke()
                    return@setOnCompletionListener
                }
                if (isLoop) play(currentIndex, autoplay = true, reason = "loop") else next(reason = "auto")
                onAutoAdvance?.invoke()
            }
            mp.setOnErrorListener { _, what, extra ->
                // 旧播放器被释放时的回调：直接吞掉，绝不能报给用户。
                // 但要记一笔 —— 排查 -38 时必须能分清“旧播放器的残响”和“当前播放器真的挂了”。
                if (gen != generation) {
                    Diag.log("PLAYER", "忽略旧播放器错误（${gen}代/当前${generation}代）what=$what extra=$extra")
                    return@setOnErrorListener true
                }
                onPlayerError(gen, what, extra)
                true
            }
            mp.setOnInfoListener { _, what, _ ->
                if (gen != generation) return@setOnInfoListener false
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        isBuffering = true
                        Diag.log("PLAYER", "开始缓冲（pos=${"%.1f".format(positionSec)}s）")
                    }

                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        isBuffering = false
                        Diag.log("PLAYER", "缓冲结束")
                        onBufferRecovered?.invoke()
                    }
                }
                false
            }
            acquirePowerLocks()
            val intercepted = !bypassCache && PlaybackCache.prepare(song, mode, url, mp,
                ready = { if (gen == generation) mp.prepareAsync() },
                fallback = { if (gen == generation) retryDirect(song) },
            )
            if (!intercepted) {
                mp.setDataSource(url)
                mp.prepareAsync()
            }
            // prepare 也可能卡死（息屏后网络停摆时既不报错也不回调），给它一个看门狗
            armPrepareWatchdog(gen)
        } catch (t: Throwable) {
            Diag.log("PLAYER", "prepare 抛异常: ${t.message}")
            failPlayback("无法播放：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** A cache miss caused by storage or decoder failure gets one direct network attempt. */
    private fun retryDirect(song: Song) {
        Diag.log("PLAYER", "缓存流不可用，改用直连")
        pendingSeekSec = positionSec.takeIf { it > 0.05 }
        startStreaming(song, playIntent, bypassCache = true)
        onAnyStateChange?.invoke()
    }

    private fun failPlayback(message: String) {
        release()
        restartBudget.onPlayStopped()
        lastError = message
        listener?.onError(message)
        onAnyStateChange?.invoke()
    }

    /**
     * prepare 看门狗：[PREPARE_TIMEOUT_MS] 内没就绪就按重连预算重连。
     *
     * 与错误路径对齐（[PlayerErrorPolicy.IGNORE_PAUSED] 的语义）：用户在 preparing 期间
     * 已表达暂停（playIntent 已收回）时，**绝不**违背意图自动重连开播 ——
     * 否则弱网下“通知栏按了暂停，25 秒后自己又响起来”。
     * 但也不能就此永久放弃：暂停后用户又点了播放、而 prepare 已卡死时，仍需要有人兜底重新拉流。
     * 所以暂停意图期间只降频巡逻（不消耗重连预算、不刷屏），意图恢复后接回原节奏照常处置。
     */
    private fun armPrepareWatchdog(gen: Int, patrolLogged: Boolean = false) {
        MainThread.postDelayed(PREPARE_TIMEOUT_MS) {
            if (gen != generation || isPrepared) return@postDelayed
            if (!playIntent) {
                if (!patrolLogged) {
                    Diag.log("PLAYER", "prepare 未完成但已按暂停：重连冻结（不消耗预算），等播放意图恢复")
                }
                armPrepareWatchdog(gen, patrolLogged = true)
                return@postDelayed
            }
            val attempt = restartBudget.usedCount + 1
            if (restartBudget.tryConsume()) {
                Diag.log(
                    "PLAYER",
                    "prepare 超过 ${PREPARE_TIMEOUT_MS / 1000}s 未完成，" +
                        "第 $attempt/$MAX_RESTARTS 次重连",
                )
                restartStreaming(positionSec)
            } else {
                Diag.log("PLAYER", "prepare 连续超时且重连预算用尽，放弃并提示用户")
                failPlayback("网络太慢或已断开，播放加载失败")
            }
        }
    }

    /**
     * 播放器报错：先用共享的[重连预算][MAX_RESTARTS]原地重连，用尽就停下并明确提示。
     *
     * **报错先观察，不立刻重连** —— 这是关键。
     * 现场日志（12:11 那份）：
     * ```
     * 12:11:23.667 新建播放器 第18代
     * 12:11:23.715 MediaPlayer 错误 what=-38 extra=0 第1/3 次重连   ← 建后 48ms
     * 12:11:24.021 prepared+started dur=205.0s                     ← 同一个播放器自己就绪起播了
     * ```
     * 也就是说这类 `-38` 是**假警报**（ROM 在 prepare 期间的瞬时错误），播放器本来能自己好。
     * 以前一报错就 `releasePlayer()` + 重建，重建又会触发下一次假警报：
     * “报错→重建→报错”每 0.7~0.9 秒一轮，每轮都把进度清 0、`isPlaying=false`
     * —— 用户看到的就是“一直跳回最开始播放，再暂停，再跳回去”。
     *
     * 现在：[ERROR_VERIFY_MS] 之后检查进度有没有真的在走（位置推进 ≥0.5s 即认定已恢复），
     * 恢复了就只记一行日志、继续播；确实停了（或在 prepare 里卡住）才用重连预算重连。
     */
    private fun onPlayerError(gen: Int, what: Int, extra: Int) {
        errorPending = true
        errorGen = gen
        errorWhat = what
        errorExtra = extra
        errorAtPos = positionSec
        errorDeferred = false
        Diag.log(
            "PLAYER",
            "MediaPlayer 错误 what=$what extra=$extra song='${currentSong?.name}' " +
                "pos=${"%.1f".format(positionSec)} → 先观察 ${ERROR_VERIFY_MS}ms（不立刻重连）",
        )
        verifyPlayerErrorDelayed(ERROR_VERIFY_MS)
    }

    private fun verifyPlayerErrorDelayed(delayMs: Long) {
        val gen = errorGen
        MainThread.postDelayed(delayMs) { verifyPlayerError(gen) }
    }

    private fun verifyPlayerError(gen: Int) {
        if (!errorPending || gen != errorGen || gen != generation) return

        // 唯一的“恢复”判据：音频真的在往前走（位置推进）。只看状态位会被“已经准备好但根本没播”骗到。
        when (
            PlayerErrorPolicy.verdict(
                errorAtPos = errorAtPos,
                currentPos = positionSec,
                prepared = isPrepared,
                wantPlay = playIntent,
                deferredOnce = errorDeferred,
            )
        ) {
            ErrorVerdict.RECOVERED -> {
                errorPending = false
                Diag.log(
                    "PLAYER",
                    "错误是假警报：播放器已自行恢复（what=$errorWhat/$errorExtra，" +
                        "pos=${"%.1f".format(errorAtPos)} → ${"%.1f".format(positionSec)}），继续播放",
                )
                return
            }

            ErrorVerdict.IGNORE_PAUSED -> {
                errorPending = false
                Diag.log("PLAYER", "播放已处于暂停意图，忽略这次错误的后续处理")
                return
            }

            ErrorVerdict.WAIT_MORE -> {
                errorDeferred = true
                Diag.log("PLAYER", "报错后仍停在 prepare，再等 ${ERROR_VERIFY_SLOW_MS}ms 看是否自行就绪")
                verifyPlayerErrorDelayed(ERROR_VERIFY_SLOW_MS)
                return
            }

            ErrorVerdict.RESTART -> Unit // 落到下面走重连预算
        }

        if (PlaybackCache.attached) {
            PlaybackCache.invalidate()
            currentSong?.let(::retryDirect)
            return
        }
        // 到这里才是真的停了：走重连预算
        errorPending = false
        isPlaying = false
        isPrepared = false
        restartBudget.onPlayStopped()
        releaseWifiLock()
        val at = positionSec
        val attempt = restartBudget.usedCount + 1
        Diag.log(
            "PLAYER",
            "确认播放已停（what=$errorWhat/$errorExtra pos=${"%.1f".format(at)}）→ " +
                "第$attempt/$MAX_RESTARTS 次重连",
        )
        if (restartBudget.tryConsume()) {
            val retryGeneration = ++generation
            MainThread.remove(progressTick)
            releasePlayer()
            MainThread.postDelayed(RETRY_DELAY_MS) {
                if (generation == retryGeneration && playIntent) restartStreaming(at)
            }
        } else {
            failPlayback("播放中断（$errorWhat/$errorExtra），已停止，请检查网络后重试")
            return
        }
        onAnyStateChange?.invoke()
    }

    /** 进度长时间不动（息屏后网络停摆的典型表现）→ 原地重连续播（同样受重连预算约束） */
    private fun recoverFromStall(limitMs: Long) {
        val at = positionSec
        lastAdvanceAt = System.currentTimeMillis()
        val attempt = restartBudget.usedCount + 1
        if (!restartBudget.tryConsume()) {
            Diag.log(
                "PLAYER",
                "进度 ${"%.1f".format(at)}s 已 ${limitMs / 1000}s 未推进，重连预算用尽，停止并提示",
            )
            failPlayback("网络持续卡顿，已停止播放，请检查网络后重试")
            return
        }
        Diag.log(
            "PLAYER",
            "进度 ${"%.1f".format(at)}s 已 ${limitMs / 1000}s 未推进（buffering=$isBuffering），" +
                "判定卡死，原地重连（第$attempt/$MAX_RESTARTS 次）",
        )
        restartStreaming(at)
    }

    /** 用当前歌曲重新建立播放器（可带续播位置），不改变曲目、不重载封面歌词 */
    private fun restartStreaming(resumeAtSec: Double?) {
        val song = currentSong ?: return
        if (!PlaybackCache.usingLocal) preferLiteUntil = android.os.SystemClock.elapsedRealtime() + 10 * 60_000L
        pendingSeekSec = resumeAtSec?.takeIf { it > 0.05 }
        startStreaming(song, autoplay = true, bypassCache = PlaybackCache.attached)
        onAnyStateChange?.invoke()
    }

    /** 释放播放器：先摘监听器，避免 release 期间的回调污染新歌状态 */
    private fun releasePlayer() {
        PlaybackCache.release()
        isBuffering = false
        ListeningEffects.detach()
        val mp = player ?: return
        try {
            mp.setOnPreparedListener(null)
        } catch (_: Throwable) {
        }
        try {
            mp.setOnCompletionListener(null)
        } catch (_: Throwable) {
        }
        try {
            // 这一句最关键：漏掉它，旧播放器释放途中的 -38 就会冒充当前播放器的错误
            mp.setOnErrorListener(null)
        } catch (_: Throwable) {
        }
        try {
            mp.setOnInfoListener(null)
        } catch (_: Throwable) {
        }
        try {
            mp.setOnSeekCompleteListener(null)
        } catch (_: Throwable) {
        }
        try {
            mp.reset()
        } catch (_: Throwable) {
        }
        try {
            mp.release()
        } catch (_: Throwable) {
        }
        player = null
        // 刻意**不**在这里放弃音频焦点：切歌本来就在 200ms 内完成，
        // 每首歌 abandon→request 一次会把音频通路反复拆建（蓝牙耳机上尤其明显），
        // 现场那串 -38 很可能就来自这里。暂停/停止时才还焦点（见 pauseInternal/release）。
    }

    /** 归还音频焦点（暂停/停止时） */
    private fun abandonFocus() {
        if (!hasAudioFocus) return
        hasAudioFocus = false
        try {
            audioManager?.abandonAudioFocus(focusListener)
        } catch (_: Throwable) {
        }
    }

    private fun applyRate() {
        val mp = player ?: return
        try {
            // speed 与 pitch 相同 → 效果等同网页 playbackRate（时长变 1/r，音高变 r 倍）
            val params = PlaybackParams()
                .setSpeed((rate * correction).coerceIn(0.5f, 2.0f))
                .setPitch(rate)
            mp.playbackParams = params
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 电源锁

    /**
     * 播放/缓冲期间同时持有 CPU 与 Wi-Fi 锁：
     * MediaPlayer 的 setWakeMode 只在“started”状态持锁，缓冲阶段是空窗期；
     * 加上 Wi-Fi 省电在息屏后会降速，流一断就表现为“音乐自己停了”。
     */
    private fun acquirePowerLocks() {
        if (cpuLock == null) {
            try {
                val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val lock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "caih:playback-cpu")
                lock?.setReferenceCounted(false)
                lock?.acquire(CPU_LEASE_MS)
                renewAt = SystemClock.elapsedRealtime() + CPU_LEASE_MS / 2
                cpuLock = lock
                Diag.log("POWER", "CPU 唤醒锁已获取")
            } catch (_: Throwable) {
            }
        }
        if (wifiLock == null) {
            try {
                val wm = appContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                @Suppress("DEPRECATION")
                val lock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "caih:playback-wifi")
                lock.setReferenceCounted(false)
                lock.acquire()
                wifiLock = lock
                Diag.log("POWER", "Wi-Fi 高性能锁已获取")
            } catch (_: Throwable) {
            }
        }
    }

    private fun releasePowerLocks() {
        val wifi = wifiLock
        wifiLock = null
        try {
            if (wifi != null && wifi.isHeld) wifi.release()
        } catch (_: Throwable) {
        }
        val cpu = cpuLock
        cpuLock = null
        renewAt = Long.MAX_VALUE
        try {
            if (cpu != null && cpu.isHeld) cpu.release()
        } catch (_: Throwable) {
        }
    }

    private fun acquireWifiLock() = acquirePowerLocks()

    private fun releaseWifiLock() = releasePowerLocks()

    private fun requestFocus(): Boolean {
        val am = audioManager ?: return true
        // 已经拿着焦点就别再要一遍：重复 request 会让部分 ROM 重走一遍音频路由（蓝牙尤其敏感）
        if (hasAudioFocus) return true
        val result = am.requestAudioFocus(
            focusListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN,
        )
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasAudioFocus
    }
}
